package httpapi

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"arm-driver-app/backend/gateway/internal/config"
)

func TestDiagnosticJournalIsWriteOnlyAndDeduplicatesRetries(t *testing.T) {
	const device = "cbd09566-ce23-4161-b5c5-cba174d89122"
	const record = "39b51fb4-440e-4cdc-b218-6769f423d327"
	const runID = "48d7b275-f917-41f0-b749-7dcf8af6a45e"
	body := `{"device_id":"` + device + `","entries":[{"id":"` + record + `","time":"2026-12-04T10:00:00Z","run_id":"` + runID + `","uptime_ms":4000,"app_version":"0.9.25","android_api":34,"action":"photo.queued","fields":{"kind":"vehicle_keys","token":"bogus-test-token"}}]}`
	api := newTestServer(t, config.Config{GatewayToken: "from-one-c", MobileToken: "from-mobile"})
	routes := api.Routes()
	request := func(method, token, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, "/api/mobile/diagnostics", strings.NewReader(body))
		req.Header.Set("X-Auth-Token", token)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		routes.ServeHTTP(rec, req)
		return rec
	}
	if got := request(http.MethodPost, "", body); got.Code != http.StatusUnauthorized {
		t.Fatalf("anonymous write returned %d", got.Code)
	}
	for i := 0; i < 2; i++ {
		got := request(http.MethodPost, "from-mobile", body)
		if got.Code != http.StatusOK || !strings.Contains(got.Body.String(), record) {
			t.Fatalf("write: %d %s", got.Code, got.Body)
		}
	}
	dir := filepath.Join(api.cfg.DataDir, "diagnostics", time.Now().UTC().Format(time.DateOnly))
	files, err := filepath.Glob(filepath.Join(dir, "*.json"))
	if err != nil || len(files) != 1 {
		t.Fatalf("duplicate stored batches %v, %v", files, err)
	}
	raw, err := os.ReadFile(files[0])
	if err != nil || strings.Contains(string(raw), "bogus-test-token") {
		t.Fatalf("sensitive unrelated field or no data: %v", err)
	}
	var saved diagnosticBatch
	if err := json.Unmarshal(raw, &saved); err != nil || saved.DeviceID != device ||
		len(saved.Entries) != 1 || saved.Entries[0].Fields["kind"] != "vehicle_keys" {
		t.Fatalf("stored batch malformed: %v", err)
	}
	if got := request(http.MethodGet, "from-mobile", ""); got.Code != http.StatusMethodNotAllowed {
		t.Fatalf("mobile read returned %d", got.Code)
	}
}
