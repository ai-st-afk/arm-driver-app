package httpapi

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"arm-driver-app/backend/gateway/internal/config"
	"arm-driver-app/backend/gateway/internal/storage"
)

func TestSupportInstallationsTracksVersionAndAccountByInstallation(t *testing.T) {
	const pass = "support-test!"
	const id = "39b51fb4-440e-4cdc-b218-6769f423d327"
	const assignment = "b1e4f207-9a3c-4d15-8e77-0c6b5a4d3e2f"
	api := newTestServer(t, config.Config{GatewayToken: "one-c-token", MobileToken: "mobile-token", SupportViewPassword: pass})
	postTestAssignment(t, api, assignment, 1, testDriverB, "Петров Пётр")
	if err := api.store.SaveDevice(storage.Device{DeviceID: id, DriverID: testDriverA, FCMToken: "private-fcm"}); err != nil {
		t.Fatal(err)
	}
	routes := api.Routes()
	report := func(token, driver, version string) int {
		payload := `{"device_id":"` + id + `","driver_id":"` + driver + `","package_name":"` + productionAppID +
			`","version":"` + version + `","version_code":71,"manufacturer":"Test","model":"Emulator","android_api":34}`
		req := httptest.NewRequest(http.MethodPost, "/api/mobile/installation", strings.NewReader(payload))
		req.Header.Set("X-Auth-Token", token)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		routes.ServeHTTP(rec, req)
		return rec.Code
	}
	if status := report("", testDriverA, "0.9.30"); status != http.StatusUnauthorized {
		t.Fatalf("anonymous status report: %d", status)
	}
	for _, driver := range []string{testDriverA, testDriverB} {
		if status := report("mobile-token", driver, "0.9.31"); status != http.StatusNoContent {
			t.Fatalf("status report: %d", status)
		}
	}
	now := time.Now().UTC()
	batch, err := json.Marshal(map[string]any{
		"device_id": id, "received_at": now,
		"entries": []diagnosticEntry{{Time: now.Add(-time.Hour), DriverID: testDriverA, AppVersion: "0.9.27"}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := api.store.SaveDiagnostics(now, "old", batch); err != nil {
		t.Fatal(err)
	}

	list := func(password string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/api/support/installations", nil)
		req.Header.Set("X-Auth-Token", "mobile-token")
		if password != "" {
			req.SetBasicAuth("support", password)
		}
		rec := httptest.NewRecorder()
		routes.ServeHTTP(rec, req)
		return rec
	}
	if res := list(""); res.Code != http.StatusUnauthorized {
		t.Fatalf("mobile token exposed the registry: %d", res.Code)
	}
	res := list(pass)
	var inventory struct {
		Channel       string                `json:"channel"`
		Installations []supportInstallation `json:"installations"`
	}
	if err := json.Unmarshal(res.Body.Bytes(), &inventory); err != nil || res.Code != http.StatusOK ||
		inventory.Channel != "prod" || len(inventory.Installations) != 1 {
		t.Fatalf("inventory: %d %s (%v)", res.Code, res.Body, err)
	}
	row := inventory.Installations[0]
	if row.DeviceID != id || row.DriverName != "Петров Пётр" || row.DriverID != testDriverB ||
		row.Version != "0.9.31" || row.VersionSeen == nil || row.Model != "Emulator" ||
		strings.Contains(res.Body.String(), "private-fcm") {
		t.Fatalf("unexpected installation: %s", res.Body)
	}
}
