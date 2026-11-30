package httpapi

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
)

func TestTraineePreviewDeliveryAndRevocation(t *testing.T) {
	api := newTestServer(t, config.Config{GatewayToken: "one-c", MobileToken: "mobile", TraineePreview: true})
	const assignmentID = "b1e4f207-9a3c-4d15-8e77-0c6b5a4d3e2f"
	const driverID = "3c9d1a55-77e2-4f0b-8a6c-1d2e3f405162"
	const firstTrainee = "969d951a-2577-47d8-97c1-c6b01c97e7aa"
	const secondTrainee = "a15fda10-d852-4e16-b461-54fb150aa612"

	assignment := func(version int, traineeID string) string {
		trainee := ""
		if traineeID != "" {
			trainee = "<Стажер><Идентификатор>" + traineeID + "</Идентификатор><ФИО>Петров Пётр</ФИО></Стажер>"
		}
		return `<Разнарядка><Идентификатор>` + assignmentID + `</Идентификатор><Версия>` + string(rune('0'+version)) + `</Версия><ДатаВыезда>2026-11-30</ДатаВыезда><Статус>Активна</Статус><Водитель><Идентификатор>` + driverID + `</Идентификатор></Водитель>` + trainee + `<Машина><Идентификатор>7a1b2c3d-4e5f-4a6b-8c9d-0e1f2a3b4c5d</Идентификатор></Машина><Ездки/></Разнарядка>`
	}
	request := func(method, path, token, body string, capability bool) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("X-Auth-Token", token)
		if method == http.MethodPost {
			req.Header.Set("Content-Type", "application/xml; charset=utf-8")
		}
		if capability {
			req.Header.Set("X-Client-Capabilities", "trainee-view")
		}
		rec := httptest.NewRecorder()
		api.Routes().ServeHTTP(rec, req)
		return rec
	}

	if rec := request(http.MethodPost, "/api/1c/assignments", "one-c", assignment(1, firstTrainee), false); rec.Code != http.StatusOK {
		t.Fatalf("post: %d %s", rec.Code, rec.Body.String())
	}
	path := "/api/mobile/assignments?driver_id=" + firstTrainee
	if rec := request(http.MethodGet, path, "mobile", "", false); strings.Contains(rec.Body.String(), assignmentID) {
		t.Fatalf("old client received trainee card: %s", rec.Body.String())
	}
	if rec := request(http.MethodGet, path, "mobile", "", true); !strings.Contains(rec.Body.String(), `"viewer_role":"trainee"`) {
		t.Fatalf("trainee card missing: %s", rec.Body.String())
	}
	if rec := request(http.MethodGet, "/api/mobile/assignments?driver_id="+driverID, "mobile", "", false); !strings.Contains(rec.Body.String(), assignmentID) {
		t.Fatalf("driver card missing: %s", rec.Body.String())
	}
	if rec := request(http.MethodPost, "/api/1c/assignments", "one-c", assignment(2, secondTrainee), false); rec.Code != http.StatusOK {
		t.Fatalf("replace: %d %s", rec.Code, rec.Body.String())
	}
	if rec := request(http.MethodGet, path, "mobile", "", true); strings.Contains(rec.Body.String(), assignmentID) {
		t.Fatalf("old trainee still listed: %s", rec.Body.String())
	}
	if rec := request(http.MethodGet, "/api/mobile/assignments/"+assignmentID+"?driver_id="+firstTrainee, "mobile", "", true); rec.Code != http.StatusForbidden {
		t.Fatalf("old trainee detail status = %d", rec.Code)
	}
	if rec := request(http.MethodGet, "/api/mobile/assignments?driver_id="+secondTrainee, "mobile", "", true); !strings.Contains(rec.Body.String(), assignmentID) {
		t.Fatalf("new trainee card missing: %s", rec.Body.String())
	}
	if rec := request(http.MethodPost, "/api/1c/assignments", "one-c", assignment(3, ""), false); rec.Code != http.StatusOK {
		t.Fatalf("remove: %d %s", rec.Code, rec.Body.String())
	}
	if rec := request(http.MethodGet, "/api/mobile/assignments?driver_id="+secondTrainee, "mobile", "", true); strings.Contains(rec.Body.String(), assignmentID) {
		t.Fatalf("removed trainee still listed: %s", rec.Body.String())
	}
}
