package httpapi

import (
	"encoding/xml"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
)

func TestLoadingTaskDeliveryUsesRootVersionAndCapability(t *testing.T) {
	const card = "83ecc715-db38-47c6-b117-d2896ee1fb64"
	const slot = "cb6f7006-d099-4b79-97f4-4d18a0737eed"
	const driver = "505954ce-f4bf-47a8-ab65-cc4ce40de55c"
	api := newTestServer(t, config.Config{GatewayToken: "one-c", MobileToken: "mobile"})
	packet := func(version int, state, fact, reason string) string {
		return fmt.Sprintf(`<Разнарядка><Идентификатор>%s</Идентификатор><Версия>%d</Версия><ДатаВыезда>2026-12-03</ДатаВыезда><Статус>Активна</Статус><Водитель><Идентификатор>%s</Идентификатор></Водитель><Машина><Идентификатор>dd5fdc0b-fdf7-48d3-83c6-11cd9aeb4e46</Идентификатор><ГосНомер>А366СТ43</ГосНомер></Машина><Ездки/><ЗадачаПогрузки><Слот>%s</Слот><ИдентификаторПопытки>%s</ИдентификаторПопытки><НомерПопытки>1</НомерПопытки><Роль>Исполнитель</Роль><Состояние>%s</Состояние><ПунктПогрузки>Завод</ПунктПогрузки><Факт>%s</Факт><Причина>%s</Причина></ЗадачаПогрузки></Разнарядка>`, card, version, driver, slot, card, state, fact, reason)
	}
	request := func(method, path, body, capability string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		if method == http.MethodPost {
			req.Header.Set("X-Auth-Token", "one-c")
			req.Header.Set("Content-Type", "application/xml; charset=utf-8")
		} else {
			req.Header.Set("X-Auth-Token", "mobile")
			req.Header.Set("X-Client-Capabilities", capability)
		}
		rec := httptest.NewRecorder()
		api.Routes().ServeHTTP(rec, req)
		return rec
	}
	for _, body := range []string{
		packet(1, "Назначена", "", ""),
		packet(2, "НеВыполнил", "2026-12-03T17:05:00+03:00", "Машины нет"),
		packet(1, "Назначена", "", ""),
	} {
		if rec := request(http.MethodPost, "/api/1c/assignments", body, ""); rec.Code != http.StatusOK {
			t.Fatalf("post: %d %s", rec.Code, rec.Body.String())
		}
	}
	path := "/api/mobile/assignments?driver_id=" + driver
	if rec := request(http.MethodGet, path, "", "trainee-view"); strings.Contains(rec.Body.String(), card) {
		t.Fatalf("old client received task: %s", rec.Body.String())
	}
	if rec := request(http.MethodGet, path, "", "trainee-view,loading-task-view"); !strings.Contains(rec.Body.String(), `"state":"НеВыполнил"`) || !strings.Contains(rec.Body.String(), `"version":2`) {
		t.Fatalf("new client did not receive latest task: %s", rec.Body.String())
	}
}

func TestLoadingTaskEventsKeepSlotAndAssignment(t *testing.T) {
	const card = "83ecc715-db38-47c6-b117-d2896ee1fb64"
	const slot = "cb6f7006-d099-4b79-97f4-4d18a0737eed"
	const driver = "505954ce-f4bf-47a8-ab65-cc4ce40de55c"
	batch := eventsRequest{Events: []eventRequest{{
		ID: "d53e4298-410c-4da0-8d7b-075f15db0ee3", AssignmentID: card,
		DriverID: driver, SlotID: slot, Type: "НеВыполнилПогрузку",
		Time: "2026-12-03T17:05:00+03:00", Reason: "Машины нет у погрузки",
	}}}
	forwarded := eventsRequestToXML(batch)
	if err := validateEvents(forwarded); err != nil {
		t.Fatal(err)
	}
	raw, err := xml.Marshal(forwarded)
	if err != nil {
		t.Fatal(err)
	}
	for _, element := range []string{"<Разнарядка>" + card + "</Разнарядка>", "<Слот>" + slot + "</Слот>", "<Причина>Машины нет у погрузки</Причина>"} {
		if !strings.Contains(string(raw), element) {
			t.Fatalf("missing %s in %s", element, raw)
		}
	}
	if strings.Contains(string(raw), "<Ездка>") {
		t.Fatalf("loading task event must not have trip: %s", raw)
	}
	forwarded.Events[0].Reason = ""
	if err := validateEvents(forwarded); err == nil {
		t.Fatal("failure without reason must be rejected")
	}
}
