package httpapi

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"mime"
	"net/http"
	"path/filepath"
	"runtime/debug"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"arm-driver-app/backend/gateway/internal/config"
	"arm-driver-app/backend/gateway/internal/push"
	"arm-driver-app/backend/gateway/internal/storage"
)

const maxXMLBody = 4 << 20
const maxDocumentBody = 12 << 20
const maxPhotoBytes = 5 << 20

// Значение <Статус> из контракта 1С. Пустой список ездок отменой не
// считается — только явный статус (инвариант 4 из AGENTS.md).
const statusCancelled = "Отменена"

// Тип события, по которому гасим напоминания: водитель принял разнарядку.
const eventTypeAcknowledged = "Ознакомление"

type Server struct {
	cfg                     config.Config
	logger                  *slog.Logger
	client                  *http.Client
	store                   *storage.Store
	push                    push.Sender
	supportAuthMu           sync.Mutex
	supportFailedAttempts   int
	supportAttemptWindowEnd time.Time
	appReleaseMu            sync.Mutex
	verifiedAPK             verifiedAPK
}

func NewServer(cfg config.Config, logger *slog.Logger, client *http.Client, store *storage.Store, pushSender push.Sender) *Server {
	return &Server{cfg: cfg, logger: logger, client: client, store: store, push: pushSender}
}

func (s *Server) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.health)
	mux.HandleFunc("GET /readyz", s.ready)
	mux.HandleFunc("POST /api/1c/assignments", s.receiveAssignment)
	mux.HandleFunc("POST /api/mobile/devices", s.registerDevice)
	mux.HandleFunc("GET /api/mobile/assignments", s.listAssignments)
	mux.HandleFunc("GET /api/mobile/assignments/{id}/xml", s.assignmentByIDXML)
	mux.HandleFunc("GET /api/mobile/assignments/{id}", s.assignmentByID)
	mux.HandleFunc("POST /api/mobile/events", s.receiveEvents)
	mux.HandleFunc("GET /api/mobile/events/{id}/result", s.workEventResult)
	mux.HandleFunc("POST /api/mobile/documents", s.uploadDocument)
	mux.HandleFunc("POST /api/mobile/diagnostics", s.receiveDiagnostics)
	mux.HandleFunc("POST /api/mobile/installation", s.receiveInstallation)
	mux.HandleFunc("GET /api/support/installations", s.supportInstallations)
	mux.HandleFunc("GET /api/support/assignments", s.supportAssignments)
	mux.HandleFunc("GET /api/support/assignment", s.supportAssignment)
	mux.HandleFunc("GET /api/mobile/drivers/{id}", s.driverByID)
	mux.HandleFunc("GET /api/mobile/app/latest", s.latestAppVersion)
	mux.HandleFunc("GET /api/mobile/app/download", s.downloadApp)
	mux.HandleFunc("GET /download", s.publicDownloadApp)
	mux.HandleFunc("/web", webGone)
	mux.HandleFunc("/web/", webGone)
	mux.HandleFunc("/api/web/", webGone)
	return s.recover(s.requestLog(mux))
}

func webGone(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(http.StatusGone)
	_, _ = w.Write([]byte("Веб-приложение АРМ водителя отключено.\n"))
}

func (s *Server) health(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	_, _ = w.Write([]byte("ok\n"))
}

func (s *Server) ready(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	status := map[string]any{
		"status":           "ok",
		"one_c_configured": s.cfg.OneCBaseURL != "",
		"fcm_configured":   s.cfg.FCMCredsFile != "",
	}
	_ = json.NewEncoder(w).Encode(status)
}

func (s *Server) receiveAssignment(w http.ResponseWriter, r *http.Request) {
	if !s.authorized1C(r) {
		writeXMLError(w, http.StatusUnauthorized, "неверный X-Auth-Token")
		return
	}

	body, ok := readXMLBody(w, r)
	if !ok {
		return
	}

	var assignment assignmentXML
	if err := xml.Unmarshal(body, &assignment); err != nil {
		writeXMLError(w, http.StatusBadRequest, "некорректный XML: "+err.Error())
		return
	}
	if err := validateAssignment(assignment); err != nil {
		writeXMLError(w, http.StatusBadRequest, err.Error())
		return
	}

	traineeID := ""
	if assignment.Trainee != nil && assignment.Trainee.ID != assignment.Driver.ID {
		traineeID = assignment.Trainee.ID
	}
	var additionalIDs []string
	for _, person := range assignment.AdditionalDrivers {
		if person.ID != assignment.Driver.ID && !slices.Contains(additionalIDs, person.ID) {
			additionalIDs = append(additionalIDs, person.ID)
		}
	}
	meta, existingMeta, saved, err := s.store.SaveAssignmentWithRecipients(
		assignment.ID, assignment.Version, assignment.Driver.ID, traineeID, additionalIDs, body,
	)
	if err != nil {
		s.logger.ErrorContext(r.Context(), "assignment save failed", "error", err)
		writeXMLError(w, http.StatusInternalServerError, "не удалось сохранить разнарядку для доставки")
		return
	}
	if !saved {
		s.logger.InfoContext(
			r.Context(),
			"older assignment ignored",
			"id", assignment.ID,
			"version", assignment.Version,
			"stored_version", meta.Version,
		)
		writeXML(w, http.StatusOK, resultXML{Status: "ok"})
		return
	}
	isNewAssignment := existingMeta.ID == ""
	reassignedFrom := ""
	if !isNewAssignment && existingMeta.DriverID != assignment.Driver.ID {
		reassignedFrom = existingMeta.DriverID
	}
	if assignment.LoadingTask != nil {
		kind := push.KindLoadingUpdated
		if isNewAssignment {
			kind = push.KindLoadingNew
		}
		if assignment.LoadingTask.State == "Отменена" {
			kind = push.KindLoadingCancelled
		}
		if device, err := s.store.GetDevice(assignment.Driver.ID); err == nil && device.LoadingTaskView {
			if err := s.push.SendAssignment(r.Context(), push.AssignmentNotification{
				Kind: kind, AssignmentID: assignment.ID, Version: assignment.Version, DriverID: assignment.Driver.ID,
			}); err != nil {
				s.logger.ErrorContext(r.Context(), "loading task push failed", "error", err, "assignment", assignment.ID)
			}
		} else {
			s.logger.WarnContext(r.Context(), "loading task push skipped: compatible device not registered", "assignment", assignment.ID, "driver", assignment.Driver.ID)
		}
		if s.cfg.TraineePreview {
			s.notifyViewers(r.Context(), existingMeta, meta)
		}
		s.logger.InfoContext(r.Context(), "loading task accepted", "id", assignment.ID, "version", assignment.Version, "slot", assignment.LoadingTask.SlotID)
		writeXML(w, http.StatusOK, resultXML{Status: "ok"})
		return
	}

	// Отменённая разнарядка (в том числе переданная другому водителю) —
	// это не «новая», а предупреждение, и напоминать по ней больше нечего.
	cancelled := strings.EqualFold(assignment.Status, statusCancelled)
	kind := push.KindUpdated
	switch {
	case cancelled:
		kind = push.KindCancelled
	case isNewAssignment, reassignedFrom != "":
		kind = push.KindNew
	}

	switch {
	case cancelled:
		if err := s.store.CancelReminders(assignment.ID); err != nil {
			s.logger.ErrorContext(r.Context(), "cancel reminders failed", "error", err, "assignment", assignment.ID)
		}
	case reassignedFrom != "":
		// Напоминания «не принята» шли прежнему водителю — теперь они для
		// нового, отсчёт с момента передачи.
		if err := s.store.CancelReminders(assignment.ID); err != nil {
			s.logger.ErrorContext(r.Context(), "cancel reminders failed", "error", err, "assignment", assignment.ID)
		}
		s.scheduleReminders(r.Context(), assignment)
	case isNewAssignment:
		// Ревизию уже известной разнарядки напоминаниями не трогаем: если
		// водитель её принял, CancelReminders уже снял их при приёме, и
		// заново заводить клок «не принята» здесь нельзя. Если ещё не принял —
		// исходные напоминания от первой версии продолжают тикать как есть.
		s.scheduleReminders(r.Context(), assignment)
	}

	// Пуш — не источник истины: разнарядка уже сохранена и доступна
	// мобильному приложению по GET (оно и само её забирает при каждом
	// возврате на экран). Раньше сбой пуша (протухший токен устройства,
	// FCM недоступен и т.п.) валил весь ответ 1С — диспетчер видел
	// пугающую ошибку обмена по разнарядке, которая на самом деле дошла
	// до водителя нормально. Не блокируем приём: логируем и продолжаем,
	// как уже сделано чуть ниже для пуша прежнему водителю при передаче.
	if err := s.push.SendAssignment(r.Context(), push.AssignmentNotification{
		Kind:         kind,
		AssignmentID: assignment.ID,
		Version:      assignment.Version,
		DriverID:     assignment.Driver.ID,
	}); err != nil {
		s.logger.ErrorContext(r.Context(), "assignment push failed", "error", err, "assignment", assignment.ID)
	}

	if reassignedFrom != "" && s.deviceViewerRole(meta, reassignedFrom) == "" {
		// Прежнему водителю — отмена. Разнарядка у нового уже сохранена и
		// доставлена, поэтому сбой этого пуша приём не валит: прежний
		// водитель всё равно увидит отмену в выдаче при обновлении.
		if err := s.push.SendAssignment(r.Context(), push.AssignmentNotification{
			Kind:         push.KindCancelled,
			AssignmentID: assignment.ID,
			Version:      assignment.Version,
			DriverID:     reassignedFrom,
		}); err != nil {
			s.logger.ErrorContext(r.Context(), "reassign push failed", "error", err, "assignment", assignment.ID, "driver", reassignedFrom)
		}
	}
	if s.cfg.TraineePreview {
		s.notifyViewers(r.Context(), existingMeta, meta)
	}

	s.logger.InfoContext(
		r.Context(),
		"assignment accepted",
		"id", assignment.ID,
		"version", assignment.Version,
		"driver", assignment.Driver.ID,
		"trips", len(assignment.Trips),
	)
	writeXML(w, http.StatusOK, resultXML{Status: "ok"})
}

const additionalDriverCapability = "additional-driver-view"

func viewerRole(meta storage.AssignmentMeta, driverID string, trainee, additional bool) string {
	switch {
	case driverID == "" || meta.DriverID == driverID:
		return ""
	case trainee && meta.TraineeID == driverID:
		return "trainee"
	case additional && slices.Contains(meta.AdditionalDriverIDs, driverID):
		return "additional_driver"
	default:
		return ""
	}
}

func (s *Server) requestViewerRole(r *http.Request, meta storage.AssignmentMeta, driverID string) string {
	if !s.cfg.TraineePreview {
		return ""
	}
	return viewerRole(meta, driverID, clientSupports(r, "trainee-view"), clientSupports(r, additionalDriverCapability))
}

func (s *Server) deviceViewerRole(meta storage.AssignmentMeta, driverID string) string {
	if !s.cfg.TraineePreview {
		return ""
	}
	device, err := s.store.GetDevice(driverID)
	if err != nil {
		return ""
	}
	return viewerRole(meta, driverID, device.TraineeView, device.AdditionalDriverView)
}

func (s *Server) notifyViewers(ctx context.Context, previous, current storage.AssignmentMeta) {
	recipients := map[string]bool{}
	for _, meta := range []storage.AssignmentMeta{previous, current} {
		for _, id := range meta.AdditionalDriverIDs {
			recipients[id] = true
		}
		if meta.TraineeID != "" {
			recipients[meta.TraineeID] = true
		}
	}
	for id := range recipients {
		if id == current.DriverID {
			continue // основной водитель уже получил обычное уведомление
		}
		before, after := s.deviceViewerRole(previous, id), s.deviceViewerRole(current, id)
		var kind push.Kind
		switch {
		case after == "additional_driver" && before == "":
			kind = push.KindAdditionalDriverNew
		case after == "additional_driver":
			kind = push.KindAdditionalDriverUpdated
		case after == "trainee" && before == "":
			kind = push.KindTraineeNew
		case after == "trainee":
			kind = push.KindTraineeUpdated
		case before == "additional_driver":
			kind = push.KindAdditionalDriverRevoked
		case before == "trainee":
			kind = push.KindTraineeRevoked
		default:
			continue
		}
		if err := s.push.SendAssignment(ctx, push.AssignmentNotification{
			Kind: kind, AssignmentID: current.ID, Version: current.Version, DriverID: id,
		}); err != nil {
			s.logger.ErrorContext(ctx, "viewer push failed", "error", err, "assignment", current.ID, "driver", id, "kind", kind)
		}
	}
}

func (s *Server) scheduleReminders(ctx context.Context, assignment assignmentXML) {
	now := time.Now().UTC()
	reminders := []storage.Reminder{
		{
			AssignmentID: assignment.ID,
			DriverID:     assignment.Driver.ID,
			Version:      assignment.Version,
			Kind:         string(push.KindReminder30),
			DueAt:        now.Add(time.Duration(s.cfg.AssignmentReminderFirstMinutes) * time.Minute),
		},
		{
			AssignmentID: assignment.ID,
			DriverID:     assignment.Driver.ID,
			Version:      assignment.Version,
			Kind:         string(push.KindReminder10),
			DueAt:        now.Add(time.Duration(s.cfg.AssignmentReminderSecondMinutes) * time.Minute),
		},
	}
	if err := s.store.ScheduleReminders(reminders); err != nil {
		// Разнарядка уже сохранена и доставлена — напоминания не повод
		// валить приём, но молчать об ошибке нельзя.
		s.logger.ErrorContext(ctx, "schedule reminders failed", "error", err, "assignment", assignment.ID)
	}
}

// SendDueReminders вызывается фоновым воркером раз в минуту: шлёт
// напоминания, которым пора, и забывает их.
func (s *Server) SendDueReminders(ctx context.Context, now time.Time) {
	due, err := s.store.DueReminders(now)
	if err != nil {
		s.logger.ErrorContext(ctx, "read due reminders failed", "error", err)
		return
	}
	for _, reminder := range due {
		err := s.push.SendAssignment(ctx, push.AssignmentNotification{
			Kind:         push.Kind(reminder.Kind),
			AssignmentID: reminder.AssignmentID,
			Version:      reminder.Version,
			DriverID:     reminder.DriverID,
		})
		if err != nil {
			s.logger.ErrorContext(
				ctx,
				"reminder push failed",
				"error", err,
				"assignment", reminder.AssignmentID,
				"kind", reminder.Kind,
			)
			continue
		}
		s.logger.InfoContext(
			ctx,
			"reminder sent",
			"assignment", reminder.AssignmentID,
			"driver", reminder.DriverID,
			"kind", reminder.Kind,
		)
	}
}

func (s *Server) registerDevice(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}

	var device deviceRequest
	if !readJSONBody(w, r, &device) {
		return
	}
	if err := s.store.SaveDevice(storage.Device{
		DriverID:             device.DriverID,
		DeviceID:             device.DeviceID,
		FCMToken:             device.FCMToken,
		TraineeView:          device.TraineeView,
		AdditionalDriverView: clientSupports(r, additionalDriverCapability),
		LoadingTaskView:      device.LoadingTaskView,
	}); err != nil {
		writeJSONError(w, http.StatusBadRequest, "validation_error", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

// listAssignments отдаёт разнарядки водителя за последние
// cfg.AssignmentListWindowHours часов, свежие первыми. Заменяет прежний
// "current" (одна последняя разнарядка на водителя) — за день у водителя
// может быть несколько разнарядок, и старая не должна прятаться за новой.
func (s *Server) listAssignments(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	driverID := r.URL.Query().Get("driver_id")
	if driverID == "" {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "обязателен query-параметр driver_id")
		return
	}

	since := time.Now().UTC().Add(-time.Duration(s.cfg.AssignmentListWindowHours) * time.Hour)
	metas, err := s.store.ListAssignmentsForDriver(driverID, since)
	if err != nil {
		s.logger.ErrorContext(r.Context(), "assignment list read failed", "error", err, "driver", driverID)
		writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать разнарядки")
		return
	}
	if s.cfg.TraineePreview {
		viewerMetas, err := s.store.ListAssignmentsForViewer(driverID, since,
			clientSupports(r, "trainee-view"), clientSupports(r, additionalDriverCapability))
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать разнарядки для просмотра")
			return
		}
		for _, viewerMeta := range viewerMetas {
			if !slices.ContainsFunc(metas, func(meta storage.AssignmentMeta) bool { return meta.ID == viewerMeta.ID }) {
				metas = append(metas, viewerMeta)
			}
		}
	}
	slices.SortFunc(metas, func(a, b storage.AssignmentMeta) int { return b.ReceivedAt.Compare(a.ReceivedAt) })

	assignments := make([]assignmentResponse, 0, len(metas))
	photoCounts := s.requestVehiclePhotos(driverID)
	for _, meta := range metas {
		raw, latest, err := s.store.GetAssignment(meta.ID)
		if err != nil {
			s.logger.ErrorContext(r.Context(), "assignment content read failed", "error", err, "assignment", meta.ID)
			writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать разнарядку")
			return
		}
		assignment, ok := parseStoredAssignmentJSON(w, raw)
		if !ok {
			return
		}
		response := s.mobileAssignmentResponse(assignment)
		if response.WorkState != "" && !clientSupports(r, "work-intervals") {
			continue
		}
		if response.LoadingTask != nil && !clientSupports(r, "loading-task-view") {
			continue
		}
		if role := s.requestViewerRole(r, latest, driverID); role != "" {
			response.ViewerRole = role
		} else if latest.DriverID != driverID {
			if !slices.Contains(latest.PreviousDriverIDs, driverID) {
				continue
			}
			markReassigned(&response)
		}
		s.applyVehiclePhotoCompletion(r, assignment, driverID, &response, photoCounts)
		assignments = append(assignments, response)
	}
	writeJSON(w, http.StatusOK, assignmentsListResponse{Assignments: assignments})
}

// ФИО водителя по GUID — чтобы при привязке телефона сразу видеть, к кому
// он привязан, а не ждать первой разнарядки в окне выдачи. Справочника
// водителей у шлюза нет (источник — 1С), поэтому имя берём из последней
// пришедшей от 1С разнарядки этого водителя за весь срок хранения.
func (s *Server) driverByID(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	id := r.PathValue("id")
	metas, err := s.store.ListAssignmentsForDriver(id, time.Time{})
	if err != nil {
		s.logger.ErrorContext(r.Context(), "driver lookup failed", "error", err, "driver", id)
		writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать разнарядки водителя")
		return
	}
	for _, meta := range metas {
		// Разнарядку, переданную другому, не берём: в ней уже чужое ФИО.
		if meta.DriverID != id {
			continue
		}
		raw, _, err := s.store.GetAssignment(meta.ID)
		if err != nil {
			continue
		}
		var assignment assignmentXML
		if xml.Unmarshal(raw, &assignment) != nil {
			continue
		}
		if name := strings.TrimSpace(assignment.Driver.Name); name != "" {
			writeJSON(w, http.StatusOK, driverResponse{ID: id, Name: name})
			return
		}
	}
	if s.cfg.TraineePreview {
		viewerMetas, err := s.store.ListAssignmentsForViewer(id, time.Time{},
			clientSupports(r, "trainee-view"), clientSupports(r, additionalDriverCapability))
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать разнарядки для просмотра")
			return
		}
		for _, meta := range viewerMetas {
			raw, latest, err := s.store.GetAssignment(meta.ID)
			if err != nil {
				continue
			}
			role := s.requestViewerRole(r, latest, id)
			var assignment assignmentXML
			if role == "" || xml.Unmarshal(raw, &assignment) != nil {
				continue
			}
			people := assignment.AdditionalDrivers
			if role == "trainee" && assignment.Trainee != nil {
				people = append([]personXML{*assignment.Trainee}, people...)
			}
			for _, person := range people {
				if name := strings.TrimSpace(person.Name); person.ID == id && name != "" {
					writeJSON(w, http.StatusOK, driverResponse{ID: id, Name: name})
					return
				}
			}
		}
	}
	writeJSONError(w, http.StatusNotFound, "driver_unknown", "водитель пока неизвестен: от 1С не приходило ни одной его разнарядки")
}

func (s *Server) assignmentByID(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	id := r.PathValue("id")
	if id == "" {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "пустой идентификатор разнарядки")
		return
	}

	raw, meta, err := s.store.GetAssignment(id)
	if err != nil {
		if errors.Is(err, storage.ErrNotFound) {
			writeJSONError(w, http.StatusNotFound, "not_found", "разнарядка не найдена")
			return
		}
		s.logger.ErrorContext(r.Context(), "assignment read failed", "error", err, "assignment", id)
		writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать разнарядку")
		return
	}
	assignment, ok := parseStoredAssignmentJSON(w, raw)
	if !ok {
		return
	}
	response := s.mobileAssignmentResponse(assignment)
	if response.WorkState != "" && !clientSupports(r, "work-intervals") {
		writeJSONError(w, http.StatusForbidden, "work_intervals_unsupported", "обновите приложение для работы с разнарядкой")
		return
	}
	if response.LoadingTask != nil && !clientSupports(r, "loading-task-view") {
		writeJSONError(w, http.StatusForbidden, "unsupported_client", "для задачи погрузки нужно обновить приложение")
		return
	}
	// Старые клиенты могли запрашивать карточку без driver_id.
	driverID := r.URL.Query().Get("driver_id")
	if driverID != "" && driverID != meta.DriverID {
		if role := s.requestViewerRole(r, meta, driverID); role != "" {
			response.ViewerRole = role
		} else if slices.Contains(meta.PreviousDriverIDs, driverID) {
			markReassigned(&response)
		} else if s.cfg.TraineePreview || viewerRole(meta, driverID, true, true) != "" {
			writeJSONError(w, http.StatusForbidden, "forbidden", "разнарядка не назначена этому сотруднику")
			return
		}
	}
	s.applyVehiclePhotoCompletion(r, assignment, driverID, &response, s.requestVehiclePhotos(driverID))
	writeJSON(w, http.StatusOK, response)
}

const reassignedReason = "Разнарядка передана другому водителю"

func (s *Server) applyVehiclePhotoCompletion(r *http.Request, assignment assignmentXML, driverID string,
	response *assignmentResponse, photoCounts func() (map[storage.VehiclePhotoScope]storage.VehiclePhotoCounts, error)) {
	if driverID == "" || assignment.Driver.ID != driverID || !response.KeysIssued ||
		response.ShiftClosed || response.LoadingTask != nil || strings.EqualFold(response.Status, statusCancelled) ||
		strings.EqualFold(response.Status, "Заменена") {
		return
	}
	counts, err := s.vehiclePhotoCounts(assignment, photoCounts)
	if err != nil {
		s.logger.ErrorContext(r.Context(), "vehicle photo confirmation check failed", "assignment", assignment.ID, "error", err)
		return
	}
	response.VehicleKeysPhotosConfirmed = counts.Keys == 4
	response.VehicleMedicPhotosConfirmed = counts.Medic == 4
}

func (s *Server) requestVehiclePhotos(driverID string) func() (map[storage.VehiclePhotoScope]storage.VehiclePhotoCounts, error) {
	return sync.OnceValues(func() (map[storage.VehiclePhotoScope]storage.VehiclePhotoCounts, error) {
		return s.store.DeliveredVehiclePhotos(driverID)
	})
}

func (s *Server) vehiclePhotoCounts(assignment assignmentXML,
	photoCounts func() (map[storage.VehiclePhotoScope]storage.VehiclePhotoCounts, error)) (storage.VehiclePhotoCounts, error) {
	byScope, err := photoCounts()
	scope := storage.VehiclePhotoScope{AssignmentID: assignment.ID, VehicleID: assignment.Vehicle.ID, KeysIssuedAt: assignment.KeysIssuedAt}
	counts := byScope[scope]
	if err != nil || counts.Keys == 4 {
		return counts, err
	}
	recovered, err := s.store.HasVehicleKeysRecovery(assignment.ID, assignment.Driver.ID, assignment.KeysIssuedAt)
	if recovered {
		counts.Keys = 4
	}
	return counts, err
}

func (s *Server) vehiclePhotoReceipt(doc storage.DocumentMeta, kind, side, takenAt string) *storage.VehiclePhotoReceipt {
	if doc.TripID != "" || doc.AssignmentID == "" || (kind != "vehicle_keys" && kind != "vehicle_medic") {
		return nil
	}
	switch side {
	case "Спереди", "Сзади", "Слева", "Справа":
	default:
		return nil
	}
	raw, _, err := s.store.GetAssignment(doc.AssignmentID)
	if err != nil {
		return nil
	}
	var a assignmentXML
	if xml.Unmarshal(raw, &a) != nil || a.Driver.ID != doc.DriverID || a.Vehicle.ID == "" ||
		a.LoadingTask != nil || !strings.EqualFold(a.KeysIssued, "true") {
		return nil
	}
	if a.KeysIssuedAt != "" {
		issued, err := time.Parse(time.RFC3339, a.KeysIssuedAt)
		taken, takenErr := time.Parse(time.RFC3339, takenAt)
		if err != nil || takenErr != nil || taken.Before(issued) {
			return nil
		}
	}
	return &storage.VehiclePhotoReceipt{Kind: kind, Side: side, VehicleID: a.Vehicle.ID, KeysIssuedAt: a.KeysIssuedAt}
}

func (s *Server) mobileAssignmentResponse(assignment assignmentXML) assignmentResponse {
	if !s.cfg.TraineePreview {
		assignment.Trainee = nil
		assignment.AdditionalDrivers = nil
	}
	return assignmentToResponse(assignment)
}

func markReassigned(response *assignmentResponse) {
	response.Status = statusCancelled
	response.CancelReason = reassignedReason
}

func (s *Server) assignmentByIDXML(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeXMLError(w, http.StatusUnauthorized, "неверный X-Auth-Token")
		return
	}
	id := r.PathValue("id")
	if id == "" {
		writeXMLError(w, http.StatusBadRequest, "пустой идентификатор разнарядки")
		return
	}

	raw, meta, err := s.store.GetAssignment(id)
	if err != nil {
		if errors.Is(err, storage.ErrNotFound) {
			writeXMLError(w, http.StatusNotFound, "разнарядка не найдена")
			return
		}
		s.logger.ErrorContext(r.Context(), "assignment read failed", "error", err, "assignment", id)
		writeXMLError(w, http.StatusInternalServerError, "не удалось прочитать разнарядку")
		return
	}
	if !s.cfg.TraineePreview {
		var assignment assignmentXML
		if err := xml.Unmarshal(raw, &assignment); err != nil {
			writeXMLError(w, http.StatusInternalServerError, "не удалось прочитать разнарядку")
			return
		}
		if assignment.Trainee != nil || len(assignment.AdditionalDrivers) != 0 {
			writeXMLError(w, http.StatusForbidden, "выдача полного XML с составом участников отключена")
			return
		}
	}
	writeRawXML(w, http.StatusOK, raw, meta)
}

func (s *Server) receiveEvents(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}

	var req eventsRequest
	if !readJSONBody(w, r, &req) {
		return
	}
	events := eventsRequestToXML(req)
	if err := validateEvents(events); err != nil {
		writeJSONError(w, http.StatusBadRequest, "validation_error", err.Error())
		return
	}
	if s.cfg.TraineePreview {
		for _, event := range req.Events {
			_, meta, err := s.store.GetAssignment(event.AssignmentID)
			if err == nil && meta.DriverID != event.DriverID {
				writeJSONError(w, http.StatusForbidden, "assignment_read_only", "события отправляет основной водитель разнарядки")
				return
			}
		}
	}

	if s.cfg.OneCBaseURL == "" {
		writeJSONError(w, http.StatusServiceUnavailable, "one_c_not_configured", "ONE_C_BASE_URL не настроен, события не отправлены в 1С")
		return
	}

	body, err := xml.Marshal(events)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось сформировать XML событий")
		return
	}
	body = append([]byte(xml.Header), body...)

	for i, event := range req.Events {
		s.logger.InfoContext(r.Context(), "mobile event forwarding",
			"request_id", w.Header().Get("X-Request-ID"),
			"id", event.ID, "driver", event.DriverID, "assignment", event.AssignmentID,
			"trip", event.TripID, "type", event.Type, "event_time", event.Time,
			"geo_received", event.GeoTag != nil, "geo_forwarded", events.Events[i].GeoTag != nil)
	}

	respBody, statusCode, err := s.forwardToOneC(r.Context(), body)
	if err != nil {
		s.logger.ErrorContext(r.Context(), "1c forwarding failed", "request_id", w.Header().Get("X-Request-ID"), "error", err)
		writeJSONError(w, http.StatusBadGateway, "one_c_unavailable", "не удалось отправить события в 1С")
		return
	}
	var result resultXML
	if err := xml.Unmarshal(respBody, &result); err != nil {
		s.logger.ErrorContext(r.Context(), "1c response parse failed", "error", err, "status", statusCode)
		writeJSONError(w, http.StatusBadGateway, "bad_one_c_response", "1С вернула некорректный XML-ответ")
		return
	}

	// Водитель принял разнарядку — напоминать больше не о чем. Смотрим на
	// принятые 1С события, а не на сам факт запроса: отбитое событие
	// приёмом не считается.
	accepted := map[string]bool{}
	for _, event := range result.Events {
		if strings.EqualFold(event.Accepted, "true") {
			accepted[event.ID] = true
			s.logger.InfoContext(r.Context(), "1c accepted event", "request_id", w.Header().Get("X-Request-ID"), "id", event.ID)
		} else {
			// Раньше отказ 1С по конкретному событию был виден только в
			// ответе телефону, не в логах шлюза — при разборе жалобы
			// "не отправлено" приходилось гадать, что именно ответила 1С.
			s.logger.WarnContext(r.Context(), "1c rejected event", "request_id", w.Header().Get("X-Request-ID"), "id", event.ID, "error", event.Error)
		}
	}
	for _, event := range req.Events {
		if event.Type == eventTypeAcknowledged && accepted[event.ID] {
			if err := s.store.CancelReminders(event.AssignmentID); err != nil {
				s.logger.ErrorContext(r.Context(), "cancel reminders failed", "error", err, "assignment", event.AssignmentID)
			}
		}
	}

	writeJSON(w, statusCode, resultXMLToJSON(result))
}

// uploadDocument принимает фото ездки или разнарядки и пересылает его в 1С.
func (s *Server) uploadDocument(w http.ResponseWriter, r *http.Request) {
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}

	r.Body = http.MaxBytesReader(w, r.Body, maxDocumentBody)
	if err := r.ParseMultipartForm(maxDocumentBody); err != nil {
		var limit *http.MaxBytesError
		if errors.As(err, &limit) {
			writeJSONError(w, http.StatusRequestEntityTooLarge, "photo_too_large", "фото больше 5 МБ")
			return
		}
		writeJSONError(w, http.StatusBadRequest, "bad_request", "не удалось прочитать multipart-запрос: "+err.Error())
		return
	}

	photoID := r.FormValue("photo_id")
	driverID := r.FormValue("driver_id")
	assignmentID := r.FormValue("assignment_id")
	tripID := r.FormValue("trip_id")
	if photoID == "" || driverID == "" || (assignmentID == "" && tripID == "") {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "обязательны photo_id, driver_id и идентификатор разнарядки или ездки")
		return
	}
	if s.cfg.TraineePreview && assignmentID != "" {
		_, assignmentMeta, err := s.store.GetAssignment(assignmentID)
		if err == nil && assignmentMeta.DriverID != driverID {
			writeJSONError(w, http.StatusForbidden, "assignment_read_only", "фото отправляет основной водитель разнарядки")
			return
		}
	}
	// Необязательные: что на снимке и к какому событию он относится.
	// Старые версии приложения их не шлют. Значения уходят в заголовки
	// запроса к 1С, поэтому пропускаем только ожидаемый формат.
	eventID := r.FormValue("event_id")
	kind := r.FormValue("kind")
	comment := r.FormValue("comment")
	takenAt := r.FormValue("taken_at")
	if eventID != "" && !guidPattern.MatchString(eventID) {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "event_id должен быть GUID")
		return
	}
	if kind != "" && !photoKindPattern.MatchString(kind) {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "kind: только латиница в нижнем регистре и _")
		return
	}
	if tripID == "" && kind != "vehicle_keys" && kind != "vehicle_medic" && kind != "free" {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "для фото без ездки нужен kind: vehicle_keys, vehicle_medic или free")
		return
	}
	if len(comment) > 500 || strings.ContainsAny(comment, "\r\n") || len(takenAt) > 64 || strings.ContainsAny(takenAt, "\r\n") {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "некорректные comment или taken_at")
		return
	}

	file, header, err := r.FormFile("photo")
	if err != nil {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "обязателен файл photo")
		return
	}
	defer file.Close()

	data, err := io.ReadAll(io.LimitReader(file, maxPhotoBytes+1))
	if err != nil {
		writeJSONError(w, http.StatusBadRequest, "bad_request", "не удалось прочитать файл")
		return
	}

	if len(data) == 0 {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "пустой файл photo")
		return
	}
	if len(data) > maxPhotoBytes {
		writeJSONError(w, http.StatusRequestEntityTooLarge, "photo_too_large", "фото больше 5 МБ")
		return
	}

	ext := strings.ToLower(filepath.Ext(header.Filename))
	contentType := ""
	switch ext {
	case ".jpg", ".jpeg":
		ext = ".jpg"
		contentType = "image/jpeg"
	case ".png":
		contentType = "image/png"
	default:
		writeJSONError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "ожидается фото JPEG или PNG")
		return
	}

	meta, err := s.store.SaveDocument(photoID, tripID, driverID, assignmentID, ext, data)
	if err != nil {
		s.logger.ErrorContext(r.Context(), "document save failed", "error", err, "trip", tripID)
		writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось сохранить фото")
		return
	}
	s.logger.InfoContext(r.Context(), "document accepted", "request_id", w.Header().Get("X-Request-ID"), "id", meta.ID, "assignment", assignmentID, "trip", tripID, "driver", driverID,
		"event", eventID, "kind", kind, "bytes", len(data))

	if s.cfg.OneCBaseURL == "" {
		writeJSONError(w, http.StatusServiceUnavailable, "one_c_not_configured", "ONE_C_BASE_URL не настроен, фото не отправлено в 1С")
		return
	}

	receipt := s.vehiclePhotoReceipt(meta, kind, comment, takenAt)
	result, err := s.forwardPhotoToOneC(r.Context(), photoID, assignmentID, tripID, eventID, kind, takenAt, comment, contentType, data)
	if err != nil {
		s.logger.ErrorContext(r.Context(), "1c photo forwarding failed", "request_id", w.Header().Get("X-Request-ID"), "error", err, "id", photoID)
		var upstream *photoHTTPError
		if errors.As(err, &upstream) {
			switch upstream.status {
			case http.StatusBadRequest, http.StatusNotFound, http.StatusRequestEntityTooLarge:
				writeJSONError(w, upstream.status, "one_c_photo_rejected", "1С не приняла фото: "+http.StatusText(upstream.status))
				return
			}
		}
		writeJSONError(w, http.StatusBadGateway, "one_c_unavailable", "не удалось отправить фото в 1С")
		return
	}
	if !strings.EqualFold(result.Status, "ok") {
		s.logger.WarnContext(r.Context(), "1c rejected photo", "id", photoID, "error", result.Error)
		writeJSONError(w, http.StatusBadGateway, "one_c_rejected", result.Error)
		return
	}

	if err := s.store.ConfirmDocumentDelivery(meta, time.Now().UTC(), receipt); err != nil {
		// Фото уже доехало до 1С — не роняем ответ телефону из-за локальной
		// пометки, просто логируем: хуже будет держать файл дольше
		// (pendingTTL вместо deliveredTTL), а не потерять доставку.
		s.logger.ErrorContext(r.Context(), "mark document delivered failed", "error", err, "id", photoID)
	}

	s.logger.InfoContext(r.Context(), "document delivered to 1c", "request_id", w.Header().Get("X-Request-ID"), "id", photoID, "trip", tripID)
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok", "id": photoID})
}

type photoHTTPError struct{ status int }

func (e *photoHTTPError) Error() string {
	return fmt.Sprintf("1С ответила HTTP %d на фото", e.status)
}

// forwardPhotoToOneC пересылает фото в 1С по отдельному контракту
// (не через XML событий): бинарное тело как есть, метаданные в
// заголовках, идемпотентность по X-Photo-Id. См. docs/backend-api.md.
func (s *Server) forwardPhotoToOneC(
	ctx context.Context,
	photoID, assignmentID, tripID, eventID, kind, takenAt, comment, contentType string,
	data []byte,
) (photoResultXML, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.cfg.OneCPhotoURL, bytes.NewReader(data))
	if err != nil {
		return photoResultXML{}, err
	}
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("X-Photo-Id", photoID)
	req.Header.Set("X-Assignment-Id", assignmentID)
	if tripID != "" {
		req.Header.Set("X-Trip-Id", tripID)
	}
	// Согласовано с 1С 2026-10-28 (architecture.md §14 п.8): этап 1С берёт
	// по типу события X-Event-Id, в том числе если событие придёт позже
	// фото. Фото без этих заголовков (старые версии приложения) 1С
	// принимает как раньше.
	if eventID != "" {
		req.Header.Set("X-Event-Id", eventID)
	}
	if kind != "" {
		req.Header.Set("X-Photo-Kind", kind)
	}
	if takenAt != "" {
		req.Header.Set("X-Taken-At", takenAt)
	}
	if comment != "" {
		req.Header.Set("X-Comment", comment)
	}
	if s.cfg.OneCToken != "" {
		req.Header.Set("X-Auth-Token", s.cfg.OneCToken)
	}
	if s.cfg.OneCUsername != "" || s.cfg.OneCPassword != "" {
		req.SetBasicAuth(s.cfg.OneCUsername, s.cfg.OneCPassword)
	}

	resp, err := s.client.Do(req)
	if err != nil {
		return photoResultXML{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return photoResultXML{}, &photoHTTPError{status: resp.StatusCode}
	}

	respBody, err := io.ReadAll(io.LimitReader(resp.Body, maxXMLBody))
	if err != nil {
		return photoResultXML{}, err
	}

	var result photoResultXML
	if err := xml.Unmarshal(respBody, &result); err != nil {
		return photoResultXML{}, fmt.Errorf("не удалось разобрать ответ 1С (status %d): %w", resp.StatusCode, err)
	}
	return result, nil
}

func (s *Server) forwardToOneC(ctx context.Context, body []byte) ([]byte, int, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.cfg.OneCEventsURL, bytes.NewReader(body))
	if err != nil {
		return nil, 0, err
	}
	req.Header.Set("Content-Type", "application/xml; charset=utf-8")
	if s.cfg.OneCToken != "" {
		req.Header.Set("X-Auth-Token", s.cfg.OneCToken)
	}
	if s.cfg.OneCUsername != "" || s.cfg.OneCPassword != "" {
		req.SetBasicAuth(s.cfg.OneCUsername, s.cfg.OneCPassword)
	}

	resp, err := s.client.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()

	respBody, err := io.ReadAll(io.LimitReader(resp.Body, maxXMLBody))
	if err != nil {
		return nil, 0, err
	}
	return respBody, resp.StatusCode, nil
}

func (s *Server) authorized1C(r *http.Request) bool {
	if s.cfg.GatewayToken == "" {
		return true
	}
	return r.Header.Get("X-Auth-Token") == s.cfg.GatewayToken
}

func (s *Server) authorizedMobile(r *http.Request) bool {
	token := s.cfg.MobileToken
	if token == "" {
		token = s.cfg.GatewayToken
	}
	if token == "" {
		return true
	}
	return r.Header.Get("X-Auth-Token") == token
}

func clientSupports(r *http.Request, capability string) bool {
	for _, value := range strings.Split(r.Header.Get("X-Client-Capabilities"), ",") {
		if strings.TrimSpace(value) == capability {
			return true
		}
	}
	return false
}

func (s *Server) requestLog(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		requestID := r.Header.Get("X-Request-ID")
		if requestID == "" {
			requestID = newRequestID()
		}
		w.Header().Set("X-Request-ID", requestID)

		rw := &responseWriter{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(rw, r)
		s.logger.InfoContext(
			r.Context(),
			"http request",
			"request_id", requestID,
			"method", r.Method,
			"path", r.URL.Path,
			"status", rw.status,
			"bytes", rw.bytes,
			"duration", time.Since(start).String(),
			"remote", r.RemoteAddr,
		)
	})
}

func (s *Server) recover(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if recovered := recover(); recovered != nil {
				s.logger.ErrorContext(r.Context(), "panic recovered", "panic", recovered, "stack", string(debug.Stack()))
				writeXMLError(w, http.StatusInternalServerError, "внутренняя ошибка шлюза")
			}
		}()
		next.ServeHTTP(w, r)
	})
}

func readXMLBody(w http.ResponseWriter, r *http.Request) ([]byte, bool) {
	if !isXMLContent(r.Header.Get("Content-Type")) {
		writeXMLError(w, http.StatusUnsupportedMediaType, "ожидается application/xml; charset=utf-8")
		return nil, false
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxXMLBody))
	if err != nil {
		writeXMLError(w, http.StatusBadRequest, "не удалось прочитать тело запроса")
		return nil, false
	}
	if bytes.HasPrefix(body, []byte{0xEF, 0xBB, 0xBF}) {
		writeXMLError(w, http.StatusBadRequest, "XML должен быть UTF-8 без BOM")
		return nil, false
	}
	return body, true
}

func readJSONBody(w http.ResponseWriter, r *http.Request, dst any) bool {
	if !isJSONContent(r.Header.Get("Content-Type")) {
		writeJSONError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "ожидается application/json; charset=utf-8")
		return false
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxXMLBody))
	if err != nil {
		writeJSONError(w, http.StatusBadRequest, "bad_request", "не удалось прочитать тело запроса")
		return false
	}
	if err := json.Unmarshal(body, dst); err != nil {
		writeJSONError(w, http.StatusBadRequest, "bad_json", "некорректный JSON: "+err.Error())
		return false
	}
	return true
}

func isXMLContent(contentType string) bool {
	mediaType, params, err := mime.ParseMediaType(contentType)
	if err != nil {
		return false
	}
	charset := strings.ToLower(params["charset"])
	if charset != "" && charset != "utf-8" {
		return false
	}
	mediaType = strings.ToLower(strings.TrimSpace(mediaType))
	return mediaType == "application/xml" || mediaType == "text/xml"
}

func isJSONContent(contentType string) bool {
	mediaType, params, err := mime.ParseMediaType(contentType)
	if err != nil {
		return false
	}
	charset := strings.ToLower(params["charset"])
	if charset != "" && charset != "utf-8" {
		return false
	}
	mediaType = strings.ToLower(strings.TrimSpace(mediaType))
	return mediaType == "application/json"
}

func parseStoredAssignmentJSON(w http.ResponseWriter, raw []byte) (assignmentXML, bool) {
	var assignment assignmentXML
	if err := xml.Unmarshal(raw, &assignment); err != nil {
		writeJSONError(w, http.StatusInternalServerError, "bad_cached_assignment", "сохранённая разнарядка не читается как XML")
		return assignmentXML{}, false
	}
	return assignment, true
}

func writeXMLError(w http.ResponseWriter, statusCode int, message string) {
	writeXML(w, statusCode, resultXML{Status: "error", Error: message})
}

func writeXML(w http.ResponseWriter, statusCode int, value resultXML) {
	w.Header().Set("Content-Type", "application/xml; charset=utf-8")
	w.WriteHeader(statusCode)
	_, _ = w.Write([]byte(xml.Header))
	_ = xml.NewEncoder(w).Encode(value)
}

func writeJSONError(w http.ResponseWriter, statusCode int, code string, message string) {
	writeJSON(w, statusCode, errorResponse{Code: code, Error: message})
}

func writeJSON(w http.ResponseWriter, statusCode int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(statusCode)
	_ = json.NewEncoder(w).Encode(value)
}

func writeRawXML(w http.ResponseWriter, statusCode int, raw []byte, meta storage.AssignmentMeta) {
	w.Header().Set("Content-Type", "application/xml; charset=utf-8")
	w.Header().Set("X-Assignment-ID", meta.ID)
	w.Header().Set("X-Assignment-Version", strconv.Itoa(meta.Version))
	w.WriteHeader(statusCode)
	_, _ = w.Write(raw)
}

type responseWriter struct {
	http.ResponseWriter
	status int
	bytes  int
}

func (w *responseWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *responseWriter) WriteHeader(statusCode int) {
	w.status = statusCode
	w.ResponseWriter.WriteHeader(statusCode)
}

func (w *responseWriter) Write(data []byte) (int, error) {
	n, err := w.ResponseWriter.Write(data)
	w.bytes += n
	return n, err
}

func newRequestID() string {
	var raw [16]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 36)
	}
	return hex.EncodeToString(raw[:])
}
