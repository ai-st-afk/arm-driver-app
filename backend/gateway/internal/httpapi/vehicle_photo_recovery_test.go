package httpapi

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"arm-driver-app/backend/gateway/internal/config"
	"arm-driver-app/backend/gateway/internal/storage"
)

func TestVehiclePhotoRecoveryUsesMatchingDeliveredSet(t *testing.T) {
	api := newTestServer(t, config.Config{GatewayToken: "one-c", MobileToken: "mobile", TraineePreview: true})
	routes := api.Routes()
	issued := time.Now().UTC().Truncate(time.Second).Add(-time.Minute)
	xml := fmt.Sprintf(`<Разнарядка><Идентификатор>assignment</Идентификатор><Версия>3</Версия>
<ДатаВыезда>%s</ДатаВыезда><Водитель><Идентификатор>driver</Идентификатор></Водитель>
<Стажер><Идентификатор>viewer</Идентификатор></Стажер>
<Машина><Идентификатор>vehicle</Идентификатор></Машина><КлючиВыданы>true</КлючиВыданы>
<ВремяВыдачиКлючей>%s</ВремяВыдачиКлючей><Ездки/></Разнарядка>`, issued.Format("2006-01-02"), issued.Format(time.RFC3339))
	req := httptest.NewRequest(http.MethodPost, "/api/1c/assignments", strings.NewReader(xml))
	req.Header.Set("X-Auth-Token", "one-c")
	req.Header.Set("Content-Type", "application/xml")
	rec := httptest.NewRecorder()
	routes.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("assignment: %d %s", rec.Code, rec.Body)
	}

	ids := []string{"front", "rear", "left", "right"}
	for _, id := range ids {
		if _, err := api.store.SaveDocument(id, "", "driver", "assignment", ".jpg", []byte("fixture")); err != nil {
			t.Fatal(err)
		}
	}
	putRecovery := func(at time.Time, photos []string) {
		t.Helper()
		raw, err := json.Marshal([]any{map[string]any{
			"assignment_id": "assignment", "driver_id": "driver", "keys_issued_at": at, "photo_ids": photos,
		}})
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(api.cfg.DataDir, storage.VehiclePhotoRecoveriesFile), raw, 0600); err != nil {
			t.Fatal(err)
		}
	}
	check := func(path string, confirmed bool) {
		t.Helper()
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.Header.Set("X-Auth-Token", "mobile")
		req.Header.Set("X-Client-Capabilities", "trainee-view")
		rec := httptest.NewRecorder()
		routes.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK || strings.Contains(rec.Body.String(), `"vehicle_keys_photos_confirmed":true`) != confirmed {
			t.Fatalf("confirmation on %s: %d %s", path, rec.Code, rec.Body)
		}
	}

	const detail = "/api/mobile/assignments/assignment?driver_id="
	putRecovery(issued, ids)
	check(detail+"driver", false)
	for _, id := range ids {
		if err := api.store.MarkDocumentDelivered(id, time.Now()); err != nil {
			t.Fatal(err)
		}
	}
	check(detail+"driver", true)
	check("/api/mobile/assignments?driver_id=driver", true)
	check(detail+"viewer", false)
	check("/api/mobile/assignments/assignment", false)
	putRecovery(issued, []string{"front", "rear", "left", "front"})
	check(detail+"driver", false)
	putRecovery(issued.Add(time.Second), ids)
	check(detail+"driver", false)
}
