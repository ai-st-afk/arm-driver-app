package httpapi

import (
	"bytes"
	"encoding/json"
	"fmt"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
	"arm-driver-app/backend/gateway/internal/push"
)

func TestAdditionalDriverDeliveryAndRevocation(t *testing.T) {
	api := newTestServer(t, config.Config{GatewayToken: "one-c", MobileToken: "mobile", TraineePreview: true})
	sender := &recordingSender{}
	api.push = sender
	routes := api.Routes()
	const assignmentID = "9a27cf41-80e9-4404-912b-83c137052a91"
	const primary = "052828a7-8684-4f4e-9f7d-ac6bbd03c877"
	const both = "12105c65-6e16-47d7-8fab-37f7a9841ddd"
	const extra = "fd332fc7-34e1-4cc7-9716-3f2a4aa6ca6f"

	request := func(method, path, body, capabilities string) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("X-Auth-Token", "mobile")
		req.Header.Set("X-Client-Capabilities", capabilities)
		if path == "/api/1c/assignments" {
			req.Header.Set("X-Auth-Token", "one-c")
			req.Header.Set("Content-Type", "application/xml; charset=utf-8")
		} else if method == http.MethodPost {
			req.Header.Set("Content-Type", "application/json")
		}
		rec := httptest.NewRecorder()
		routes.ServeHTTP(rec, req)
		return rec
	}
	const caps = "trainee-view, additional-driver-view"
	for _, driver := range []string{both, extra} {
		body := fmt.Sprintf(`{"driver_id":%q,"device_id":"test","fcm_token":"fake","trainee_view":true}`, driver)
		if rec := request(http.MethodPost, "/api/mobile/devices", body, caps); rec.Code != http.StatusOK {
			t.Fatalf("register: %d %s", rec.Code, rec.Body)
		}
	}
	post := func(version int, trainee string, extras ...string) {
		t.Helper()
		body := fmt.Sprintf(`<Разнарядка><Идентификатор>%s</Идентификатор><Версия>%d</Версия><ДатаВыезда>2026-12-03</ДатаВыезда><Водитель><Идентификатор>%s</Идентификатор></Водитель><Машина><Идентификатор>test</Идентификатор></Машина><Ездки/>`, assignmentID, version, primary)
		if trainee != "" {
			body += "<Стажер><Идентификатор>" + trainee + "</Идентификатор></Стажер>"
		}
		if len(extras) != 0 {
			body += "<ДополнительныеВодители>"
			for _, id := range extras {
				body += "<Участник><Идентификатор>" + id + "</Идентификатор><ФИО>Иванов Иван</ФИО><ТабельныйНомер>00042</ТабельныйНомер></Участник>"
			}
			body += "</ДополнительныеВодители>"
		}
		rec := request(http.MethodPost, "/api/1c/assignments", body+"</Разнарядка>", "")
		if rec.Code != http.StatusOK {
			t.Fatalf("assignment %d: %d %s", version, rec.Code, rec.Body)
		}
	}
	list := func(driver, capabilities string) []assignmentResponse {
		t.Helper()
		rec := request(http.MethodGet, "/api/mobile/assignments?driver_id="+driver, "", capabilities)
		var payload assignmentsListResponse
		if err := json.Unmarshal(rec.Body.Bytes(), &payload); rec.Code != http.StatusOK || err != nil {
			t.Fatalf("list: %d %s (%v)", rec.Code, rec.Body, err)
		}
		return payload.Assignments
	}
	expectCard := func(driver, role string, version int) {
		t.Helper()
		items := list(driver, caps)
		if len(items) != 1 || items[0].ID != assignmentID || items[0].ViewerRole != role || items[0].Version != version {
			t.Fatalf("expected one %s card v%d: %+v", role, version, items)
		}
	}
	pushKinds := func(driver string) []push.Kind {
		var result []push.Kind
		for i, id := range sender.drivers {
			if id == driver {
				result = append(result, sender.kinds[i])
			}
		}
		return result
	}
	detail := "/api/mobile/assignments/" + assignmentID + "?driver_id="
	post(1, both, primary, both, extra, extra)
	expectCard(primary, "driver", 1)
	expectCard(both, "trainee", 1)
	expectCard(extra, "additional_driver", 1)
	if len(list(extra, "trainee-view")) != 0 {
		t.Fatal("old client received additional driver card")
	}
	if rec := request(http.MethodGet, "/api/mobile/drivers/"+extra, "", caps); rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), "Иванов Иван") {
		t.Fatalf("lookup: %d %s", rec.Code, rec.Body)
	}
	if rec := request(http.MethodGet, detail+extra, "", caps); rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"viewer_role":"additional_driver"`) {
		t.Fatalf("detail: %d %s", rec.Code, rec.Body)
	}
	events := fmt.Sprintf(`{"events":[{"id":"test","type":"Ознакомление","driver_id":%q,"assignment_id":%q,"time":"2026-12-03T08:00:00+03:00"}]}`, extra, assignmentID)
	if rec := request(http.MethodPost, "/api/mobile/events", events, caps); rec.Code != http.StatusForbidden {
		t.Fatalf("viewer event: %d %s", rec.Code, rec.Body)
	}
	var photoBody bytes.Buffer
	writer := multipart.NewWriter(&photoBody)
	for key, value := range map[string]string{"photo_id": "test", "driver_id": extra, "assignment_id": assignmentID} {
		if err := writer.WriteField(key, value); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest(http.MethodPost, "/api/mobile/documents", &photoBody)
	req.Header.Set("X-Auth-Token", "mobile")
	req.Header.Set("Content-Type", writer.FormDataContentType())
	photoResponse := httptest.NewRecorder()
	routes.ServeHTTP(photoResponse, req)
	if photoResponse.Code != http.StatusForbidden {
		t.Fatalf("viewer photo: %d %s", photoResponse.Code, photoResponse.Body)
	}
	if got := pushKinds(extra); len(got) != 1 || got[0] != push.KindAdditionalDriverNew {
		t.Fatalf("extra pushes: %v", got)
	}
	if got := pushKinds(both); len(got) != 1 || got[0] != push.KindTraineeNew {
		t.Fatalf("overlapping role pushes: %v", got)
	}

	post(2, "", both)
	post(2, both, extra) // Повтор версии не возвращает снятого участника.
	expectCard(both, "additional_driver", 2)
	if len(list(extra, caps)) != 0 {
		t.Fatal("removed additional driver still listed")
	}
	if rec := request(http.MethodGet, detail+extra, "", caps); rec.Code != http.StatusForbidden {
		t.Fatalf("removed viewer detail: %d %s", rec.Code, rec.Body)
	}
	if got := pushKinds(both); len(got) != 2 || got[1] != push.KindAdditionalDriverUpdated {
		t.Fatalf("role change lost access: %v", got)
	}
	if got := pushKinds(extra); len(got) != 2 || got[1] != push.KindAdditionalDriverRevoked {
		t.Fatalf("missing revoke: %v", got)
	}

	post(3, "") // Полный пакет без блока снимает оставшегося участника.
	if len(list(both, caps)) != 0 {
		t.Fatal("missing participant block retained former viewer")
	}
	expectCard(primary, "driver", 3)
}

func TestDisabledPreviewKeepsTeamRosterOutOfMobileResponses(t *testing.T) {
	api := newTestServer(t, config.Config{GatewayToken: "one-c", MobileToken: "mobile"})
	routes := api.Routes()
	const assignmentID = "9a27cf41-80e9-4404-912b-83c137052a91"
	const primary = "052828a7-8684-4f4e-9f7d-ac6bbd03c877"
	const trainee = "12105c65-6e16-47d7-8fab-37f7a9841ddd"
	const extra = "fd332fc7-34e1-4cc7-9716-3f2a4aa6ca6f"
	body := fmt.Sprintf(`<Разнарядка><Идентификатор>%s</Идентификатор><Версия>1</Версия><Водитель><Идентификатор>%s</Идентификатор></Водитель><Машина><Идентификатор>test</Идентификатор></Машина><Стажер><Идентификатор>%s</Идентификатор></Стажер><ДополнительныеВодители><Участник><Идентификатор>%s</Идентификатор></Участник></ДополнительныеВодители></Разнарядка>`, assignmentID, primary, trainee, extra)
	post := httptest.NewRequest(http.MethodPost, "/api/1c/assignments", strings.NewReader(body))
	post.Header.Set("X-Auth-Token", "one-c")
	post.Header.Set("Content-Type", "application/xml")
	rec := httptest.NewRecorder()
	routes.ServeHTTP(rec, post)
	if rec.Code != http.StatusOK {
		t.Fatalf("assignment: %d %s", rec.Code, rec.Body)
	}

	for _, tt := range []struct {
		path   string
		status int
	}{
		{"/api/mobile/assignments?driver_id=" + primary, http.StatusOK},
		{"/api/mobile/assignments/" + assignmentID + "?driver_id=" + primary, http.StatusOK},
		{"/api/mobile/assignments/" + assignmentID + "/xml", http.StatusForbidden},
	} {
		get := httptest.NewRequest(http.MethodGet, tt.path, nil)
		get.Header.Set("X-Auth-Token", "mobile")
		get.Header.Set("X-Client-Capabilities", "trainee-view, additional-driver-view")
		rec := httptest.NewRecorder()
		routes.ServeHTTP(rec, get)
		if rec.Code != tt.status || strings.Contains(rec.Body.String(), trainee) || strings.Contains(rec.Body.String(), extra) {
			t.Fatalf("%s: unexpected response %d %s", tt.path, rec.Code, rec.Body)
		}
	}
}
