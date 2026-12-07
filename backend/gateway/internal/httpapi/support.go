package httpapi

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"encoding/xml"
	"errors"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"arm-driver-app/backend/gateway/internal/storage"
)

const supportAttemptLimit = 8
const supportAttemptWindow = 15 * time.Minute

func (s *Server) requireSupportPassword(w http.ResponseWriter, r *http.Request) bool {
	w.Header().Set("Cache-Control", "no-store")
	password := s.cfg.SupportViewPassword
	if password == "" || password == s.cfg.MobileToken || password == s.cfg.GatewayToken ||
		password == s.cfg.OneCToken || password == s.cfg.OneCPassword {
		writeJSONError(w, http.StatusNotFound, "support_disabled", "служебный просмотр отключён")
		return false
	}
	user, supplied, ok := r.BasicAuth()
	if !ok || user != "support" {
		writeJSONError(w, http.StatusUnauthorized, "support_unauthorized", "неверный пароль служебного просмотра")
		return false
	}
	allowed, retryAfter := s.checkSupportPassword(password, supplied, time.Now())
	if allowed {
		return true
	}
	if retryAfter > 0 {
		w.Header().Set("Retry-After", strconv.Itoa(int(retryAfter/time.Second)+1))
		writeJSONError(w, http.StatusTooManyRequests, "support_rate_limited", "слишком много попыток входа")
	} else {
		writeJSONError(w, http.StatusUnauthorized, "support_unauthorized", "неверный пароль служебного просмотра")
	}
	return false
}

func (s *Server) checkSupportPassword(password, supplied string, now time.Time) (bool, time.Duration) {
	s.supportAuthMu.Lock()
	defer s.supportAuthMu.Unlock()
	if !now.Before(s.supportAttemptWindowEnd) {
		s.supportFailedAttempts = 0
		s.supportAttemptWindowEnd = now.Add(supportAttemptWindow)
	}
	if s.supportFailedAttempts >= supportAttemptLimit {
		return false, s.supportAttemptWindowEnd.Sub(now)
	}
	want, got := sha256.Sum256([]byte(password)), sha256.Sum256([]byte(supplied))
	if subtle.ConstantTimeCompare(want[:], got[:]) == 1 {
		return true, 0
	}
	s.supportFailedAttempts++
	return false, 0
}

type supportAssignmentItem struct {
	ID           string `json:"id"`
	Number       string `json:"number"`
	DriverName   string `json:"driver_name"`
	DepartureDay string `json:"departure_day"`
	Plate        string `json:"plate"`
}

func supportItem(a assignmentXML) supportAssignmentItem {
	return supportAssignmentItem{a.ID, a.Number, a.Driver.Name, a.DepartureDay, a.Vehicle.Plate}
}

func (s *Server) supportAssignments(w http.ResponseWriter, r *http.Request) {
	if !s.requireSupportPassword(w, r) {
		return
	}
	query := strings.ToLower(strings.Join(strings.Fields(r.URL.Query().Get("q")), " "))
	if utf8.RuneCountInString(query) < 1 || len(query) > 160 {
		writeJSONError(w, http.StatusBadRequest, "invalid_search", "введите фамилию водителя или номер разнарядки")
		return
	}
	metas, err := s.store.ListAssignments()
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	slices.SortFunc(metas, func(a, b storage.AssignmentMeta) int { return b.ReceivedAt.Compare(a.ReceivedAt) })
	items := make([]supportAssignmentItem, 0)
	for _, meta := range metas {
		if r.Context().Err() != nil {
			return
		}
		a, err := s.supportReadAssignment(meta.ID)
		if errors.Is(err, storage.ErrNotFound) {
			continue
		}
		if err != nil {
			s.supportReadFailed(w, r, err)
			return
		}
		name := strings.ToLower(strings.Join(strings.Fields(a.Driver.Name), " "))
		if !strings.Contains(name, query) && strings.TrimLeft(query, "0") != strings.TrimLeft(a.Number, "0") && query != a.ID {
			continue
		}
		items = append(items, supportItem(a))
		if len(items) == 30 {
			break
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"assignments": items})
}

func (s *Server) supportReadAssignment(id string) (assignmentXML, error) {
	var a assignmentXML
	raw, _, err := s.store.GetAssignment(id)
	if err != nil {
		return a, err
	}
	err = xml.Unmarshal(raw, &a)
	return a, err
}

type supportTrip struct {
	Order     int            `json:"order"`
	Status    string         `json:"status"`
	Stages    *tripStagesXML `json:"stages,omitempty"`
	NextStage *string        `json:"next_stage,omitempty"`
}

type supportAction struct {
	Time   time.Time `json:"time"`
	Action string    `json:"action"`
	Kind   string    `json:"kind,omitempty"`
	Reason string    `json:"reason,omitempty"`
	Stage  string    `json:"stage,omitempty"`
}

type supportDevice struct {
	DeviceID string          `json:"device_id"`
	Version  string          `json:"version"`
	LastSeen time.Time       `json:"last_seen"`
	Actions  []supportAction `json:"actions"`
}

func (s *Server) supportAssignment(w http.ResponseWriter, r *http.Request) {
	if !s.requireSupportPassword(w, r) {
		return
	}
	id := r.URL.Query().Get("assignment_id")
	if !guidPattern.MatchString(id) {
		writeJSONError(w, http.StatusBadRequest, "invalid_assignment", "некорректный идентификатор разнарядки")
		return
	}
	a, err := s.supportReadAssignment(id)
	if errors.Is(err, storage.ErrNotFound) {
		writeJSONError(w, http.StatusNotFound, "assignment_not_found", "разнарядка не найдена")
		return
	}
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	photos, err := s.vehiclePhotoCounts(a, s.requestVehiclePhotos(a.Driver.ID))
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	devices, err := s.supportDevices(r, a)
	if err != nil {
		s.supportReadFailed(w, r, err)
		return
	}
	trips := make([]supportTrip, 0, len(a.Trips))
	for _, trip := range a.Trips {
		trips = append(trips, supportTrip{trip.Order, trip.Status, trip.Stages, trip.NextStage})
	}
	slices.SortFunc(trips, func(a, b supportTrip) int { return a.Order - b.Order })
	writeJSON(w, http.StatusOK, map[string]any{
		"assignment": supportItem(a), "status": a.Status, "version": a.Version,
		"keys_issued": strings.EqualFold(a.KeysIssued, "true"), "shift_started": strings.EqualFold(a.ShiftStarted, "true"),
		"shift_closed": strings.EqualFold(a.ShiftClosed, "true"), "trips": trips,
		"keys_photos": photos.Keys, "medic_photos": photos.Medic, "devices": devices,
	})
}

var supportActions = map[string]bool{
	"assignment.action": true, "assignment.blocked": true,
	"trip.action": true, "trip.blocked": true, "trip.failure_action": true, "trip.failure_blocked": true,
	"event.queued": true, "event.upload_started": true, "event.upload_failed": true, "event.confirmed": true, "event.rejected": true,
	"photo.requested": true, "photo.queued": true, "photo.confirmed": true, "photo.upload_failed": true,
	"photo.save_interrupted": true, "photo.file_missing": true,
}

func (s *Server) supportDevices(r *http.Request, a assignmentXML) ([]supportDevice, error) {
	type deviceJournal struct {
		view    supportDevice
		records map[string]diagnosticEntry
		events  map[string]string
	}
	journals := map[string]*deviceJournal{}
	err := s.store.VisitDiagnosticBatches(r.Context(), time.Now(), func(raw []byte) error {
		var batch struct {
			ReceivedAt time.Time `json:"received_at"`
			diagnosticBatch
		}
		if err := json.Unmarshal(raw, &batch); err != nil {
			return err
		}
		for _, entry := range batch.Entries {
			if entry.DriverID != a.Driver.ID || entry.DriverID == "" {
				continue
			}
			journal := journals[batch.DeviceID]
			if journal == nil {
				journal = &deviceJournal{
					view:    supportDevice{DeviceID: batch.DeviceID, Actions: []supportAction{}},
					records: map[string]diagnosticEntry{}, events: map[string]string{},
				}
				journals[batch.DeviceID] = journal
			}
			if batch.ReceivedAt.After(journal.view.LastSeen) {
				journal.view.LastSeen = batch.ReceivedAt
				journal.view.Version = entry.AppVersion
			}
			if !supportActions[entry.Action] {
				continue
			}
			fields := entry.Fields
			if fields["assignment_id"] == a.ID && fields["event_id"] != "" && fields["kind"] != "" {
				journal.events[fields["event_id"]] = fields["kind"]
			}
			if fields["assignment_id"] == a.ID || (fields["assignment_id"] == "" && fields["event_id"] != "") {
				journal.records[entry.ID] = entry
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	out := make([]supportDevice, 0, len(journals))
	for _, journal := range journals {
		for _, entry := range journal.records {
			fields := entry.Fields
			eventKind, linked := journal.events[fields["event_id"]]
			if fields["assignment_id"] != a.ID && !linked {
				continue
			}
			kind := fields["kind"]
			if kind == "" {
				kind = eventKind
			}
			reason := fields["reason"]
			if reason == "" {
				reason = fields["exception"]
			}
			journal.view.Actions = append(journal.view.Actions, supportAction{entry.Time, entry.Action, kind, reason, fields["stage"]})
		}
		slices.SortFunc(journal.view.Actions, func(a, b supportAction) int { return b.Time.Compare(a.Time) })
		if len(journal.view.Actions) > 40 {
			journal.view.Actions = journal.view.Actions[:40]
		}
		out = append(out, journal.view)
	}
	slices.SortFunc(out, func(a, b supportDevice) int { return b.LastSeen.Compare(a.LastSeen) })
	return out, nil
}

func (s *Server) supportReadFailed(w http.ResponseWriter, r *http.Request, err error) {
	s.logger.ErrorContext(r.Context(), "support snapshot read failed", "error", err)
	writeJSONError(w, http.StatusInternalServerError, "support_read_failed", "не удалось прочитать служебные данные")
}
