package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"arm-driver-app/backend/gateway/internal/config"
)

func TestSupportPreviewUsesSeparatePasswordAndFiltersPhoneJournal(t *testing.T) {
	const pass = "support-test!"
	const assignment = "b1e4f207-9a3c-4d15-8e77-0c6b5a4d3e2f"
	cfg := config.Config{GatewayToken: "one-c-token", MobileToken: "mobile-token", SupportViewPassword: pass}
	api := newTestServer(t, cfg)
	postTestAssignment(t, api, assignment, 1, testDriverA, "Петров Пётр")

	now := time.Now().UTC()
	device := "b1e4f207-9a3c-4d15-8e77-0c6b5a4d3e20"
	entries := []diagnosticEntry{
		{ID: "attempt", Time: now, DriverID: testDriverA, AppVersion: "0.9.26", Action: "event.upload_started",
			Fields: map[string]string{"assignment_id": assignment, "event_id": "mine", "kind": "ПрибылНаПогрузку"}},
		{ID: "confirmed", Time: now.Add(time.Second), DriverID: testDriverA, AppVersion: "0.9.26", Action: "event.confirmed",
			Fields: map[string]string{"event_id": "mine"}},
		{ID: "unrelated", Time: now, DriverID: testDriverA, AppVersion: "0.9.26", Action: "trip.action",
			Fields: map[string]string{"assignment_id": "another", "kind": "unrelated"}},
		{ID: "other-driver", Time: now, DriverID: testDriverB, AppVersion: "0.9.26", Action: "trip.action",
			Fields: map[string]string{"assignment_id": assignment, "kind": "other-driver"}},
	}
	batch, err := json.Marshal(map[string]any{"device_id": device, "received_at": now, "entries": entries})
	if err != nil {
		t.Fatal(err)
	}
	if err := api.store.SaveDiagnostics(now, "batch", batch); err != nil {
		t.Fatal(err)
	}

	request := func(s *Server, path, password string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.Header.Set("X-Auth-Token", "mobile-token")
		if password != "" {
			req.SetBasicAuth("support", password)
		}
		rec := httptest.NewRecorder()
		s.Routes().ServeHTTP(rec, req)
		return rec
	}
	search := "/api/support/assignments?q=" + url.QueryEscape("ПЕТРОВ")
	detail := "/api/support/assignment?assignment_id=" + assignment
	for _, path := range []string{search, detail} {
		for _, bad := range []string{"", "wrong", "mobile-token"} {
			if rec := request(api, path, bad); rec.Code != http.StatusUnauthorized || strings.Contains(rec.Body.String(), "Петров") {
				t.Fatalf("driver or wrong password read %s: %d %s", path, rec.Code, rec.Body)
			}
		}
	}
	disabled := newTestServer(t, config.Config{MobileToken: pass, SupportViewPassword: pass})
	if rec := request(disabled, search, pass); rec.Code != http.StatusNotFound {
		t.Fatalf("shared mobile password unexpectedly enabled support: %d", rec.Code)
	}
	rec := request(api, search, pass)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), "Петров") || rec.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("search: %d %s", rec.Code, rec.Body)
	}
	rec = request(api, detail, pass)
	var snapshot struct {
		Devices []supportDevice `json:"devices"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &snapshot); rec.Code != http.StatusOK || err != nil {
		t.Fatalf("snapshot: %d %s (%v)", rec.Code, rec.Body, err)
	}
	if len(snapshot.Devices) != 1 || len(snapshot.Devices[0].Actions) != 2 {
		t.Fatalf("unexpected journals: %+v", snapshot.Devices)
	}
	got := snapshot.Devices[0].Actions[0]
	if got.Action != "event.confirmed" || got.Kind != "ПрибылНаПогрузку" {
		t.Fatalf("missing linked response: %+v", got)
	}
}

func TestSupportPasswordRateLimitExpires(t *testing.T) {
	api := newTestServer(t, config.Config{})
	now := time.Now()
	for i := 0; i < supportAttemptLimit; i++ {
		if ok, retry := api.checkSupportPassword("right", "wrong", now); ok || retry != 0 {
			t.Fatalf("failed attempt %d: allowed=%v retry=%v", i, ok, retry)
		}
	}
	if ok, retry := api.checkSupportPassword("right", "right", now); ok || retry != supportAttemptWindow {
		t.Fatalf("limited attempt: allowed=%v retry=%v", ok, retry)
	}
	if ok, retry := api.checkSupportPassword("right", "right", now.Add(supportAttemptWindow)); !ok || retry != 0 {
		t.Fatalf("attempt after expiry: allowed=%v retry=%v", ok, retry)
	}
}

func TestVehiclePhotoSetsFollowOnlyConfirmedCurrentAssignment(t *testing.T) {
	const assignment = "b1e4f207-9a3c-4d15-8e77-0c6b5a4d3e2f"
	issued := time.Now().Add(-time.Hour).UTC().Truncate(time.Second)
	oneC := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Photo-Id") == "reject" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		_, _ = w.Write([]byte(`<Результат статус="ok"/>`))
	}))
	defer oneC.Close()
	api := newTestServer(t, config.Config{GatewayToken: "one-c-token", MobileToken: "mobile-token", OneCBaseURL: oneC.URL})
	post := func(version int, vehicle string, keysAt time.Time) {
		t.Helper()
		xml := fmt.Sprintf(`<Разнарядка><Идентификатор>%s</Идентификатор><Версия>%d</Версия>
<ДатаВыезда>%s</ДатаВыезда><Водитель><Идентификатор>%s</Идентификатор></Водитель>
<Машина><Идентификатор>%s</Идентификатор></Машина><КлючиВыданы>true</КлючиВыданы>
<ВремяВыдачиКлючей>%s</ВремяВыдачиКлючей></Разнарядка>`, assignment, version, issued.Format(time.DateOnly), testDriverA, vehicle, keysAt.Format(time.RFC3339))
		req := httptest.NewRequest(http.MethodPost, "/api/1c/assignments", strings.NewReader(xml))
		req.Header.Set("X-Auth-Token", "one-c-token")
		req.Header.Set("Content-Type", "application/xml")
		rec := httptest.NewRecorder()
		api.Routes().ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("post: %d %s", rec.Code, rec.Body)
		}
	}
	upload := func(id, kind, side string, photoTime time.Time, code int) {
		t.Helper()
		fields := baseUploadFields()
		delete(fields, "trip_id")
		fields["assignment_id"], fields["driver_id"], fields["photo_id"] = assignment, testDriverA, id
		fields["kind"], fields["comment"], fields["taken_at"] = kind, side, photoTime.Format(time.RFC3339)
		if rec := uploadPhoto(t, api, fields); rec.Code != code {
			t.Fatalf("photo %s: %d %s", id, rec.Code, rec.Body)
		}
	}
	check := func(keys, medic bool) {
		t.Helper()
		req := httptest.NewRequest(http.MethodGet, "/api/mobile/assignments/"+assignment+"?driver_id="+testDriverA, nil)
		req.Header.Set("X-Auth-Token", "mobile-token")
		rec := httptest.NewRecorder()
		api.Routes().ServeHTTP(rec, req)
		var response assignmentResponse
		if err := json.Unmarshal(rec.Body.Bytes(), &response); rec.Code != http.StatusOK || err != nil ||
			response.VehicleKeysPhotosConfirmed != keys || response.VehicleMedicPhotosConfirmed != medic {
			t.Fatalf("assignment response: %d %s (%v)", rec.Code, rec.Body, err)
		}
	}

	post(1, "vehicle1", issued)
	fresh := issued.Add(time.Minute)
	for i, side := range []string{"Спереди", "Сзади", "Слева", "Спереди"} {
		upload(fmt.Sprintf("keys-%d", i), "vehicle_keys", side, fresh, http.StatusOK)
	}
	upload("old-photo", "vehicle_keys", "Справа", issued.Add(-time.Minute), http.StatusOK)
	upload("reject", "vehicle_keys", "Справа", fresh, http.StatusBadRequest)
	check(false, false)
	upload("accepted", "vehicle_keys", "Справа", fresh, http.StatusOK)
	check(true, false)
	for i, side := range []string{"Спереди", "Сзади", "Слева", "Справа"} {
		upload(fmt.Sprintf("medic-%d", i), "vehicle_medic", side, fresh, http.StatusOK)
	}
	check(true, true)
	post(2, "vehicle2", issued.Add(time.Second))
	check(false, false)
}
