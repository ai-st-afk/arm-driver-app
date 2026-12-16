package httpapi

import (
	"encoding/json"
	"encoding/xml"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
)

const (
	workEventID    = "9c99ef0f-0419-47bc-9071-f86fa9257758"
	workAID        = "83ecc715-db38-47c6-b117-d2896ee1fb64"
	workBID        = "cb6f7006-d099-4b79-97f4-4d18a0737eed"
	workIntervalID = "505954ce-f4bf-47a8-ab65-cc4ce40de55c"
	workDriverID   = "dd5fdc0b-fdf7-48d3-83c6-11cd9aeb4e46"
)

func TestWorkIntervalDeliveryAndEventResult(t *testing.T) {
	status := "ВОбработке"
	oneC := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, password, ok := r.BasicAuth()
		if !ok || user != "one-c-user" || password != "test-password" || r.Header.Get("X-Auth-Token") != "one-c" {
			t.Error("missing 1C authorization")
		}
		if r.Method == http.MethodPost && r.URL.Path == "/prtr_driver/events" {
			raw, _ := io.ReadAll(r.Body)
			var batch eventsXML
			if err := xml.Unmarshal(raw, &batch); err != nil || len(batch.Events) != 1 {
				t.Errorf("unexpected event XML: %s (%v)", raw, err)
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			event := batch.Events[0]
			if event.ID != workEventID || event.WorkIntervalID != workIntervalID ||
				event.Assignment != workAID || event.Type != "ПриостановкаСмены" || event.TripID != "" {
				t.Errorf("invalid work transition: %+v", event)
			}
			fmt.Fprintf(w, `<Результат статус="ok"><Событие ид="%s" принято="true"/></Результат>`, workEventID)
			return
		}
		if r.Method != http.MethodGet || r.URL.Path != "/prtr_driver/events/"+workEventID+"/result" {
			t.Errorf("unexpected path %s %s", r.Method, r.URL.Path)
			w.WriteHeader(http.StatusNotFound)
			return
		}
		result := workResult{EventID: workEventID, EventType: "ПриостановкаСмены", Status: status}
		switch status {
		case "Применено":
			result.Versions = []workResultVersion{{ID: workAID, Version: 13}, {ID: workBID, Version: 10}}
		case "Отклонено":
			result.Error = &workResultError{Code: "ЕстьНачатаяЕздка", Message: "Закончите текущую ездку"}
		}
		_ = json.NewEncoder(w).Encode(result)
	}))
	defer oneC.Close()
	api := newTestServer(t, config.Config{
		MobileToken: "mobile", GatewayToken: "gateway",
		OneCBaseURL: oneC.URL, OneCToken: "one-c", OneCUsername: "one-c-user", OneCPassword: "test-password",
	}).Routes()
	request := func(method, path, body, token, content, capability string) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("X-Auth-Token", token)
		req.Header.Set("Content-Type", content)
		req.Header.Set("X-Client-Capabilities", capability)
		rec := httptest.NewRecorder()
		api.ServeHTTP(rec, req)
		return rec
	}
	packet := func(version int, state, intervalState string) string {
		return fmt.Sprintf(`<Разнарядка><Идентификатор>%s</Идентификатор><Версия>%d</Версия>
		<ДатаВыезда>2026-12-16</ДатаВыезда><Статус>Активна</Статус>
		<Водитель><Идентификатор>%s</Идентификатор></Водитель><Машина><Идентификатор>truck</Идентификатор></Машина>
		<СостояниеРаботы>%s</СостояниеРаботы>
		<ИнтервалыРаботы><Интервал><Идентификатор>%s</Идентификатор><Состояние>%s</Состояние>
		<НачалоПлан>2026-12-16T08:00:00+03:00</НачалоПлан></Интервал></ИнтервалыРаботы><Ездки/>
		</Разнарядка>`, workAID, version, workDriverID, state, workIntervalID, intervalState)
	}
	for _, body := range []string{packet(12, "ВРаботе", "ВРаботе"), packet(13, "Приостановлена", "Завершён"), packet(12, "ВРаботе", "ВРаботе")} {
		if rec := request(http.MethodPost, "/api/1c/assignments", body, "gateway", "application/xml", ""); rec.Code != http.StatusOK {
			t.Fatalf("assignment post: %d %s", rec.Code, rec.Body)
		}
	}
	path := "/api/mobile/assignments?driver_id=" + workDriverID
	if rec := request(http.MethodGet, path, "", "mobile", "", ""); strings.Contains(rec.Body.String(), workAID) {
		t.Fatalf("old app received the work packet: %s", rec.Body)
	}
	rec := request(http.MethodGet, path, "", "mobile", "", "work-intervals")
	if !strings.Contains(rec.Body.String(), `"version":13`) ||
		!strings.Contains(rec.Body.String(), `"work_state":"Приостановлена"`) ||
		!strings.Contains(rec.Body.String(), workIntervalID) {
		t.Fatalf("work assignment list: %d %s", rec.Code, rec.Body)
	}
	body := fmt.Sprintf(`{"events":[{"id":"%s","type":"ПриостановкаСмены","driver_id":"%s","assignment_id":"%s",
		"work_interval_id":"%s","time":"2026-12-16T10:00:00+03:00"}]}`, workEventID, workDriverID, workAID, workIntervalID)
	if rec := request(http.MethodPost, "/api/mobile/events", body, "mobile", "application/json", ""); rec.Code != http.StatusOK ||
		!strings.Contains(rec.Body.String(), `"accepted":true`) {
		t.Fatalf("buffer acknowledgement: %d %s", rec.Code, rec.Body)
	}
	for _, state := range []string{"ВОбработке", "Применено", "Отклонено"} {
		status = state
		rec := request(http.MethodGet, "/api/mobile/events/"+workEventID+"/result", "", "mobile", "", "")
		var result workResult
		if err := json.Unmarshal(rec.Body.Bytes(), &result); rec.Code != http.StatusOK || err != nil || result.Status != state {
			t.Fatalf("work result: %d %s (%v)", rec.Code, rec.Body, err)
		}
		if state == "Применено" && (len(result.Versions) != 2 || result.Versions[1].ID != workBID) {
			t.Fatalf("lost requirement for the second card: %+v", result.Versions)
		}
		if state == "Отклонено" && (result.Error == nil || result.Error.Code != "ЕстьНачатаяЕздка") {
			t.Fatalf("lost rejection reason: %+v", result)
		}
	}
}
