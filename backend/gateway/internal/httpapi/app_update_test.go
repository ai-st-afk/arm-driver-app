package httpapi

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"arm-driver-app/backend/gateway/internal/config"
)

func releaseFixture(t *testing.T, dir, version, marker, gateway string, minVersion int) (releaseManifest, []byte) {
	t.Helper()
	var contents bytes.Buffer
	archive := zip.NewWriter(&contents)
	entries := map[string]string{"classes.dex": gateway + "\x00" + version + "\x00"}
	if marker != "" {
		entries[apkChannelAsset] = marker + "\n"
	}
	for name, data := range entries {
		w, err := archive.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := w.Write([]byte(data)); err != nil {
			t.Fatal(err)
		}
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	apk := contents.Bytes()
	manifest := releaseManifest{
		VersionCode: 37, VersionName: version, MinSupportedVersionCode: minVersion,
		File: "arm-driver-" + version + ".apk", SHA256: fmt.Sprintf("%x", sha256.Sum256(apk)), Size: int64(len(apk)),
	}
	saveTestManifest(t, dir, manifest)
	if err := os.WriteFile(filepath.Join(dir, manifest.File), apk, 0o644); err != nil {
		t.Fatal(err)
	}
	return manifest, apk
}

func saveTestManifest(t *testing.T, dir string, manifest releaseManifest) {
	t.Helper()
	raw, err := json.Marshal(manifest)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "latest.json"), raw, 0o644); err != nil {
		t.Fatal(err)
	}
}

func getApp(api *Server, path string, headers http.Header) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodGet, path, nil)
	req.Header.Set("X-Auth-Token", "mobile-token")
	for key, values := range headers {
		req.Header[key] = values
	}
	rec := httptest.NewRecorder()
	api.Routes().ServeHTTP(rec, req)
	return rec
}

func TestProductionAPKEndpoints(t *testing.T) {
	dir := t.TempDir()
	api := newTestServer(t, config.Config{MobileToken: "mobile-token", ReleasesDir: dir})
	if rec := getApp(api, "/api/mobile/app/latest", nil); rec.Code != http.StatusNotFound {
		t.Fatalf("no release: %d %s", rec.Code, rec.Body)
	}
	manifest, apk := releaseFixture(t, dir, "0.9.0", productionAppID, prodGatewayURL, 36)
	latest := getApp(api, "/api/mobile/app/latest", nil)
	if latest.Code != http.StatusOK {
		t.Fatalf("latest: %d %s", latest.Code, latest.Body)
	}
	var info appVersionResponse
	if err := json.Unmarshal(latest.Body.Bytes(), &info); err != nil {
		t.Fatal(err)
	}
	if info.VersionName != manifest.VersionName || info.VersionCode != 37 || info.MinSupportedVersionCode != 36 ||
		info.SHA256 != manifest.SHA256 || info.Size != manifest.Size || strings.Contains(latest.Body.String(), manifest.File) {
		t.Fatalf("wrong release: %s", latest.Body)
	}
	part := getApp(api, "/api/mobile/app/download", http.Header{"Range": {"bytes=6-"}})
	if part.Code != http.StatusPartialContent || !bytes.Equal(part.Body.Bytes(), apk[6:]) {
		t.Fatalf("range: %d", part.Code)
	}
	if part.Header().Get("Content-Type") != "application/vnd.android.package-archive" {
		t.Fatalf("range content type: %s", part.Header().Get("Content-Type"))
	}
	assertPublic := func(expectedFile string, expected []byte) {
		t.Helper()
		rec := httptest.NewRecorder()
		api.Routes().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/download", nil))
		if rec.Code != http.StatusOK || !bytes.Equal(rec.Body.Bytes(), expected) ||
			rec.Header().Get("Content-Disposition") != "attachment; filename="+expectedFile ||
			rec.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("public download: %d %v", rec.Code, rec.Header())
		}
	}
	assertPublic(manifest.File, apk)
	replacement, replacementAPK := releaseFixture(t, dir, "0.9.1", productionAppID, prodGatewayURL, 0)
	assertPublic(replacement.File, replacementAPK)

	for _, path := range []string{"/api/mobile/app/latest", "/api/mobile/app/download"} {
		rec := httptest.NewRecorder()
		api.Routes().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("%s without token: %d", path, rec.Code)
		}
	}
}

func TestTest3UpdatesOnlyTheIsolatedTestApp(t *testing.T) {
	prodDir, testDir := t.TempDir(), t.TempDir()
	releaseFixture(t, prodDir, "0.9.0", productionAppID, prodGatewayURL, 0)
	api := newTestServer(t, config.Config{MobileToken: "mobile-token", ReleasesDir: prodDir, IsolatedTestReleasesDir: testDir})
	if rec := getApp(api, "/download", nil); rec.Code != http.StatusNotFound {
		t.Fatalf("test QR fell back to production: %d", rec.Code)
	}
	app := http.Header{"X-Client-Application-Id": {testAppID}}
	if rec := getApp(api, "/api/mobile/app/latest", app); rec.Code != http.StatusNotFound {
		t.Fatalf("test update fell back to production: %d", rec.Code)
	}
	manifest, apk := releaseFixture(t, testDir, "0.9.0-test3", testAppID, testGatewayURL, 0)
	for _, app := range []string{"", productionAppID} {
		for _, path := range []string{"/api/mobile/app/latest", "/api/mobile/app/download", "/api/mobile/app/recovery"} {
			if rec := getApp(api, path, http.Header{"X-Client-Application-Id": {app}}); rec.Code != http.StatusNotFound {
				t.Fatalf("test3 exposed automatic update %s (%s): %d", path, app, rec.Code)
			}
		}
	}
	if rec := getApp(api, "/api/mobile/app/latest", app); rec.Code != http.StatusOK ||
		!strings.Contains(rec.Body.String(), manifest.SHA256) {
		t.Fatalf("test update manifest: %d %s", rec.Code, rec.Body)
	}
	if rec := getApp(api, "/api/mobile/app/download", app); rec.Code != http.StatusOK || !bytes.Equal(rec.Body.Bytes(), apk) {
		t.Fatalf("test update APK: %d", rec.Code)
	}
	if rec := getApp(api, "/api/mobile/app/recovery", app); rec.Code != http.StatusNotFound {
		t.Fatalf("legacy recovery endpoint: %d", rec.Code)
	}
	if rec := getApp(api, "/download", nil); rec.Code != http.StatusOK || !bytes.Equal(rec.Body.Bytes(), apk) {
		t.Fatalf("test QR download: %d", rec.Code)
	}
}

func TestAPKReleaseRejectsCrossChannelAndInvalidFiles(t *testing.T) {
	for _, test := range []struct {
		name, version, marker, gateway string
		test3                          bool
	}{
		{"test version in prod", "0.9.0-test3", testAppID, testGatewayURL, false},
		{"prod version with test dex", "0.9.0", productionAppID, testGatewayURL, false},
		{"prod version with test marker", "0.9.0", testAppID, prodGatewayURL, false},
		{"legacy shared test package", "0.9.0-test3", "", testGatewayURL, true},
		{"prod apk in test", "0.9.0", productionAppID, prodGatewayURL, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := t.TempDir()
			releaseFixture(t, dir, test.version, test.marker, test.gateway, 0)
			cfg := config.Config{MobileToken: "mobile-token", ReleasesDir: dir}
			if test.test3 {
				cfg.IsolatedTestReleasesDir = dir
			}
			api := newTestServer(t, cfg)
			if rec := getApp(api, "/download", nil); rec.Code != http.StatusInternalServerError {
				t.Fatalf("cross-channel download: %d", rec.Code)
			}
		})
	}
	dir := t.TempDir()
	manifest, _ := releaseFixture(t, dir, "0.9.0", productionAppID, prodGatewayURL, 0)
	api := newTestServer(t, config.Config{MobileToken: "mobile-token", ReleasesDir: dir})
	if rec := getApp(api, "/api/mobile/app/latest", http.Header{"X-Client-Application-Id": {testAppID}}); rec.Code != http.StatusNotFound {
		t.Fatalf("test client on prod: %d", rec.Code)
	}
	invalid := []releaseManifest{manifest, manifest, manifest}
	invalid[0].File = "../config.env"
	invalid[1].MinSupportedVersionCode = manifest.VersionCode + 1
	invalid[2].SHA256 = strings.Repeat("a", 64)
	for _, m := range invalid {
		saveTestManifest(t, dir, m)
		if rec := getApp(api, "/api/mobile/app/latest", nil); rec.Code != http.StatusInternalServerError {
			t.Fatalf("invalid manifest %+v: %d", m, rec.Code)
		}
	}
}

func TestPinnedLegacyProdAPK(t *testing.T) {
	dir := t.TempDir()
	manifest, _ := releaseFixture(t, dir, "0.9.30", "", prodGatewayURL, 0)
	api := newTestServer(t, config.Config{MobileToken: "mobile-token", ReleasesDir: dir, LegacyProductionAPK: manifest.SHA256})
	if rec := getApp(api, "/api/mobile/app/latest", nil); rec.Code != http.StatusOK {
		t.Fatalf("pinned prod release: %d %s", rec.Code, rec.Body)
	}
	releaseFixture(t, dir, "0.9.31", "", prodGatewayURL, 0)
	if rec := getApp(api, "/api/mobile/app/latest", nil); rec.Code != http.StatusInternalServerError {
		t.Fatalf("unverified old-style release: %d", rec.Code)
	}
}
