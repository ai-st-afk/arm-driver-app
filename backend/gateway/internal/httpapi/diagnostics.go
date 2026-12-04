package httpapi

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"

	"arm-driver-app/backend/gateway/internal/storage"
)

const maxDiagnosticBody = 512 << 10

var diagnosticAction = regexp.MustCompile(`^[a-z][a-z0-9._]{0,69}$`)
var diagnosticVersion = regexp.MustCompile(`^[a-zA-Z0-9._-]{1,48}$`)
var diagnosticFields = map[string]bool{
	"assignment_id": true, "trip_id": true, "event_id": true, "photo_id": true, "request_id": true,
	"version": true, "kind": true, "reason": true, "stage": true, "size": true, "count": true,
	"status": true, "duration_ms": true, "source": true, "role": true, "screen": true,
	"expected": true, "actual": true, "has_geo": true, "confirmed": true, "step": true,
	"exception": true, "frames": true, "route": true, "method": true,
}

type diagnosticEntry struct {
	ID         string            `json:"id"`
	Time       time.Time         `json:"time"`
	RunID      string            `json:"run_id"`
	UptimeMS   int64             `json:"uptime_ms"`
	AppVersion string            `json:"app_version"`
	AndroidAPI int               `json:"android_api"`
	DriverID   string            `json:"driver_id,omitempty"`
	Action     string            `json:"action"`
	Fields     map[string]string `json:"fields,omitempty"`
}

type diagnosticBatch struct {
	DeviceID string            `json:"device_id"`
	Entries  []diagnosticEntry `json:"entries"`
}

func (s *Server) receiveDiagnostics(w http.ResponseWriter, r *http.Request) {
	// Этот маршрут всегда закрыт токеном, даже на незаполненной конфигурации.
	if (s.cfg.MobileToken == "" && s.cfg.GatewayToken == "") || !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	if !isJSONContent(r.Header.Get("Content-Type")) {
		writeJSONError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "ожидается application/json")
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxDiagnosticBody))
	if err != nil {
		writeJSONError(w, http.StatusRequestEntityTooLarge, "diagnostic_batch_too_large", "превышен размер пакета диагностики")
		return
	}
	var batch diagnosticBatch
	if err := json.Unmarshal(body, &batch); err != nil || !guidPattern.MatchString(batch.DeviceID) || len(batch.Entries) == 0 || len(batch.Entries) > 64 {
		writeJSONError(w, http.StatusBadRequest, "invalid_diagnostic_batch", "некорректный пакет диагностики")
		return
	}

	ids := make([]string, 0, len(batch.Entries))
	for i := range batch.Entries {
		entry := &batch.Entries[i]
		if !guidPattern.MatchString(entry.ID) || !guidPattern.MatchString(entry.RunID) || entry.Time.IsZero() ||
			!diagnosticAction.MatchString(entry.Action) || !diagnosticVersion.MatchString(entry.AppVersion) ||
			entry.UptimeMS < 0 || entry.AndroidAPI < 1 || entry.AndroidAPI > 999 ||
			entry.DriverID != "" && !guidPattern.MatchString(entry.DriverID) {
			writeJSONError(w, http.StatusBadRequest, "invalid_diagnostic_entry", "некорректная запись диагностики")
			return
		}
		for key, value := range entry.Fields {
			if !diagnosticFields[key] || len(value) > 4096 {
				delete(entry.Fields, key)
			}
		}
		ids = append(ids, entry.ID)
	}

	now := time.Now().UTC()
	stored, err := json.Marshal(struct {
		ReceivedAt time.Time `json:"received_at"`
		diagnosticBatch
	}{ReceivedAt: now, diagnosticBatch: batch})
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "diagnostic_encoding_failed", "не удалось обработать журнал")
		return
	}
	if err := s.store.SaveDiagnostics(now, batch.DeviceID+"|"+strings.Join(ids, "|"), stored); err != nil {
		s.logger.WarnContext(r.Context(), "diagnostic batch save failed", "error", err)
		status := http.StatusInternalServerError
		if errors.Is(err, storage.ErrDiagnosticQuota) {
			status = http.StatusTooManyRequests
		}
		writeJSONError(w, status, "diagnostic_save_failed", "журнал не сохранён")
		return
	}
	writeJSON(w, http.StatusOK, map[string][]string{"accepted_ids": ids})
}
