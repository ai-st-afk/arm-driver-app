package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
)

func TestDriverCommentsFollowAssignmentVersions(t *testing.T) {
	api := newTestServer(t, config.Config{GatewayToken: "one-c-token", MobileToken: "mobile-token"})
	handler := api.Routes()
	post := func(version int, first, second string) {
		t.Helper()
		xml := fmt.Sprintf(`<Разнарядка>
<Идентификатор>a</Идентификатор><Версия>%d</Версия>
<Водитель><Идентификатор>d</Идентификатор></Водитель>
<Машина><Идентификатор>v</Идентификатор></Машина>
<Ездки>
<Ездка><Идентификатор>first</Идентификатор><Порядок>1</Порядок>%s</Ездка>
<Ездка><Идентификатор>second</Идентификатор><Порядок>2</Порядок>%s</Ездка>
</Ездки></Разнарядка>`, version, first, second)
		req := httptest.NewRequest(http.MethodPost, "/api/1c/assignments", strings.NewReader(xml))
		req.Header.Set("Content-Type", "application/xml; charset=utf-8")
		req.Header.Set("X-Auth-Token", "one-c-token")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("POST version %d: %d %s", version, rec.Code, rec.Body.String())
		}
	}
	assertComments := func(version int, want map[string]string) {
		t.Helper()
		for _, path := range []string{"/api/mobile/assignments/a?driver_id=d", "/api/mobile/assignments?driver_id=d"} {
			req := httptest.NewRequest(http.MethodGet, path, nil)
			req.Header.Set("X-Auth-Token", "mobile-token")
			rec := httptest.NewRecorder()
			handler.ServeHTTP(rec, req)
			if rec.Code != http.StatusOK {
				t.Fatalf("GET %s: %d %s", path, rec.Code, rec.Body.String())
			}
			var a assignmentResponse
			if strings.Contains(path, "/a?") {
				if err := json.Unmarshal(rec.Body.Bytes(), &a); err != nil {
					t.Fatal(err)
				}
			} else {
				var list assignmentsListResponse
				if err := json.Unmarshal(rec.Body.Bytes(), &list); err != nil || len(list.Assignments) != 1 {
					t.Fatalf("invalid list response: %s (%v)", rec.Body.String(), err)
				}
				a = list.Assignments[0]
			}
			got := map[string]string{}
			for _, trip := range a.Trips {
				got[trip.ID] = trip.DriverComment
			}
			if a.Version != version || !reflect.DeepEqual(got, want) {
				t.Fatalf("GET %s: version=%d comments=%v, want version=%d comments=%v", path, a.Version, got, version, want)
			}
		}
	}
	first := "<КомментарийДляВодителя>Заезд через КПП № 2</КомментарийДляВодителя>"
	second := "<КомментарийДляВодителя> Позвонить прорабу </КомментарийДляВодителя>"
	post(1, first, second)
	assertComments(1, map[string]string{"first": "Заезд через КПП № 2", "second": "Позвонить прорабу"})
	post(2, strings.Replace(first, "№ 2", "№ 3", 1), "")
	assertComments(2, map[string]string{"first": "Заезд через КПП № 3", "second": ""})
	post(3, "<КомментарийДляВодителя/>", "<КомментарийДляВодителя>   </КомментарийДляВодителя>")
	post(3, first, second)
	post(2, first, second)
	assertComments(3, map[string]string{"first": "", "second": ""})
}
