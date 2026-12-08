package httpapi

import (
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
	"unicode"

	"arm-driver-app/backend/gateway/internal/storage"
)

func (s *Server) receiveInstallation(w http.ResponseWriter, r *http.Request) {
	if (s.cfg.MobileToken == "" && s.cfg.GatewayToken == "") || !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 4096)
	var installation storage.Installation
	if !readJSONBody(w, r, &installation) {
		return
	}
	if !guidPattern.MatchString(installation.DeviceID) ||
		(installation.DriverID != "" && !guidPattern.MatchString(installation.DriverID)) ||
		!diagnosticVersion.MatchString(installation.Version) || installation.VersionCode <= 0 ||
		(installation.PackageName != productionAppID && installation.PackageName != testAppID) ||
		installation.AndroidAPI < 29 || installation.AndroidAPI > 999 ||
		!validModelLabel(installation.Manufacturer) || !validModelLabel(installation.Model) {
		writeJSONError(w, http.StatusBadRequest, "invalid_installation", "некорректные данные установки")
		return
	}
	now := time.Now().UTC()
	if err := s.store.SaveInstallation(installation, now); err != nil {
		s.logger.WarnContext(r.Context(), "installation report save failed", "error", err)
		writeJSONError(w, http.StatusServiceUnavailable, "report_save_failed", "сведения об установке не сохранены")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func validModelLabel(value string) bool {
	return len(value) <= 128 && !strings.ContainsFunc(value, unicode.IsControl)
}

type supportInstallation struct {
	storage.Installation
	DriverName string `json:"driver_name,omitempty"`
}

func (s *Server) supportInstallations(w http.ResponseWriter, r *http.Request) {
	if !s.requireSupportPassword(w, r) {
		return
	}
	rows, err := s.store.ListInstallations()
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	installations := make(map[string]supportInstallation, len(rows))
	registered := make(map[string]bool, len(rows))
	for _, row := range rows {
		installations[row.DeviceID] = supportInstallation{Installation: row}
		registered[row.DeviceID] = row.DriverID != ""
	}
	driverSeen := make(map[string]time.Time)
	cutoff := time.Now().Add(-24 * time.Hour)
	err = s.store.VisitDiagnosticBatchesSince(r.Context(), cutoff, func(raw []byte) error {
		var batch struct {
			ReceivedAt time.Time `json:"received_at"`
			diagnosticBatch
		}
		if err := json.Unmarshal(raw, &batch); err != nil {
			return err
		}
		row := installations[batch.DeviceID]
		if row.VersionCode > 0 || batch.ReceivedAt.Before(cutoff) {
			return nil
		}
		row.DeviceID = batch.DeviceID
		if batch.ReceivedAt.After(row.LastSeen) {
			row.LastSeen = batch.ReceivedAt
		}
		for _, entry := range batch.Entries {
			if row.VersionSeen == nil || entry.Time.After(*row.VersionSeen) {
				at := entry.Time
				row.VersionSeen = &at
				row.Version = entry.AppVersion
				row.AndroidAPI = entry.AndroidAPI
			}
			if !registered[batch.DeviceID] && entry.DriverID != "" && entry.Time.After(driverSeen[batch.DeviceID]) {
				row.DriverID = entry.DriverID
				driverSeen[batch.DeviceID] = entry.Time
			}
		}
		installations[batch.DeviceID] = row
		return nil
	})
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	names, err := s.installationDriverNames(installations)
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	result := make([]supportInstallation, 0, len(installations))
	for _, row := range installations {
		row.DriverName = names[row.DriverID]
		result = append(result, row)
	}
	slices.SortFunc(result, func(a, b supportInstallation) int {
		if c := b.LastSeen.Compare(a.LastSeen); c != 0 {
			return c
		}
		return strings.Compare(a.DeviceID, b.DeviceID)
	})
	channel := "prod"
	if s.cfg.IsolatedTestReleasesDir != "" {
		channel = "test3"
	}
	writeJSON(w, http.StatusOK, map[string]any{"channel": channel, "installations": result})
}

func (s *Server) installationDriverNames(installations map[string]supportInstallation) (map[string]string, error) {
	needed := make(map[string]bool)
	for _, row := range installations {
		if row.DriverID != "" {
			needed[row.DriverID] = true
		}
	}
	names := make(map[string]string, len(needed))
	metas, err := s.store.ListAssignments()
	if err != nil {
		return nil, err
	}
	slices.SortFunc(metas, func(a, b storage.AssignmentMeta) int { return b.ReceivedAt.Compare(a.ReceivedAt) })
	for _, meta := range metas {
		if !needed[meta.DriverID] {
			continue
		}
		a, err := s.supportReadAssignment(meta.ID)
		if errors.Is(err, storage.ErrNotFound) {
			continue
		}
		if err != nil {
			return nil, err
		}
		if needed[a.Driver.ID] && a.Driver.Name != "" {
			names[a.Driver.ID] = a.Driver.Name
			delete(needed, a.Driver.ID)
		}
	}
	return names, nil
}
