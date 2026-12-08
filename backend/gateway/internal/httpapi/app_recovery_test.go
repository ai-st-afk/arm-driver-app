package httpapi

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
)

func TestLegacyAppRecoveryOnlyReturnsPublicProductionReleaseToListedDevice(t *testing.T) {
	api := newTestServer(t, config.Config{MobileToken: "mobile-token", IsolatedTestReleasesDir: t.TempDir()})
	const listed = "fa47df09-e496-4e52-9af0-46b05fa8995e"
	const other = "0c535da8-865f-49b0-811a-5e1ddb2d7b30"
	c := legacyAppRecovery{
		DeviceIDs: []string{listed},
		Release: appVersionResponse{
			VersionCode: 70, VersionName: "0.9.30", SHA256: strings.Repeat("a", 64), Size: 14500000,
		},
	}
	raw, err := json.Marshal(c)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(api.cfg.DataDir, appRecoveryFile), raw, 0600); err != nil {
		t.Fatal(err)
	}
	path := "/api/mobile/app/recovery?device_id="
	if rec := getApp(api, path+other, nil); rec.Code != http.StatusNotFound {
		t.Fatalf("unlisted recovery: %d %s", rec.Code, rec.Body)
	}
	if rec := getApp(api, path+listed, http.Header{"X-Auth-Token": {"wrong"}}); rec.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized recovery: %d %s", rec.Code, rec.Body)
	}
	rec := getApp(api, path+listed, nil)
	if rec.Code != http.StatusOK || rec.Header().Get("Cache-Control") != "no-store" ||
		!strings.Contains(rec.Body.String(), "0.9.30") || strings.Contains(rec.Body.String(), listed) {
		t.Fatalf("listed recovery: %d %s", rec.Code, rec.Body)
	}
}
