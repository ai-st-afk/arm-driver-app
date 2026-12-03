package push

import (
	"context"
	"log/slog"

	"arm-driver-app/backend/gateway/internal/storage"
)

// Kind — что именно случилось с разнарядкой. Текст уведомления строится по
// нему здесь, а не на телефоне: правка формулировки не должна требовать
// релиза приложения.
type Kind string

const (
	KindNew                     Kind = "assignment_new"
	KindUpdated                 Kind = "assignment_updated"
	KindReminder30              Kind = "assignment_reminder_30"
	KindReminder10              Kind = "assignment_reminder_10"
	KindCancelled               Kind = "assignment_cancelled"
	KindTraineeNew              Kind = "trainee_assignment_new"
	KindTraineeUpdated          Kind = "trainee_assignment_updated"
	KindTraineeRevoked          Kind = "trainee_assignment_revoked"
	KindAdditionalDriverNew     Kind = "additional_driver_assignment_new"
	KindAdditionalDriverUpdated Kind = "additional_driver_assignment_updated"
	KindAdditionalDriverRevoked Kind = "additional_driver_assignment_revoked"
	KindLoadingNew              Kind = "loading_task_new"
	KindLoadingUpdated          Kind = "loading_task_updated"
	KindLoadingCancelled        Kind = "loading_task_cancelled"
)

type AssignmentNotification struct {
	Kind         Kind
	AssignmentID string
	Version      int
	DriverID     string
}

func (n AssignmentNotification) Title() string {
	switch n.Kind {
	case KindReminder30, KindReminder10:
		return "Разнарядка не принята"
	case KindCancelled:
		return "Разнарядка отменена"
	case KindTraineeNew:
		return "Новый маршрут для стажёра"
	case KindTraineeUpdated:
		return "Маршрут стажёра изменён"
	case KindTraineeRevoked:
		return "Маршрут стажёра снят"
	case KindAdditionalDriverNew:
		return "Новый маршрут для просмотра"
	case KindAdditionalDriverUpdated:
		return "Маршрут для просмотра изменён"
	case KindAdditionalDriverRevoked:
		return "Доступ к маршруту снят"
	case KindLoadingNew:
		return "Погрузка другого ТС"
	case KindLoadingUpdated:
		return "Погрузка другого ТС: изменение"
	case KindLoadingCancelled:
		return "Погрузка другого ТС отменена"
	case KindUpdated:
		return "Разнарядка изменена"
	default:
		return "Новая разнарядка"
	}
}

func (n AssignmentNotification) Body() string {
	switch n.Kind {
	case KindReminder30:
		return "Вы ещё не приняли разнарядку на завтра. Осталось 30 минут."
	case KindReminder10:
		return "Осталось 10 минут, чтобы принять разнарядку. Иначе её передадут другому водителю."
	case KindCancelled:
		return "Разнарядку передали другому водителю."
	case KindTraineeNew, KindTraineeUpdated, KindAdditionalDriverNew, KindAdditionalDriverUpdated:
		return "Откройте маршрут для просмотра. Отметки выполняет водитель."
	case KindTraineeRevoked:
		return "Вы больше не назначены стажёром в этой разнарядке."
	case KindAdditionalDriverRevoked:
		return "Разнарядка больше недоступна для просмотра."
	case KindLoadingNew, KindLoadingUpdated:
		return "Откройте карточку погрузки и проверьте состояние задачи."
	case KindLoadingCancelled:
		return "Задача погрузки отменена диспетчером."
	case KindUpdated:
		// Правки бывают на уровне одной ездки (в т.ч. её отмена) — конкретику
		// водитель увидит в приложении, тут не гадаем что именно изменилось.
		return "В разнарядке или маршруте есть изменения. Проверьте в приложении."
	default:
		return "Пришла разнарядка. Откройте приложение и примите её."
	}
}

type Sender interface {
	SendAssignment(ctx context.Context, notification AssignmentNotification) error
}

type DeviceLookup interface {
	GetDevice(driverID string) (storage.Device, error)
}

type LogSender struct {
	logger  *slog.Logger
	devices DeviceLookup
}

func NewLogSender(logger *slog.Logger, devices DeviceLookup) *LogSender {
	return &LogSender{logger: logger, devices: devices}
}

func (s *LogSender) SendAssignment(ctx context.Context, notification AssignmentNotification) error {
	device, err := s.devices.GetDevice(notification.DriverID)
	if err != nil {
		s.logger.WarnContext(
			ctx,
			"assignment push skipped: device token not registered",
			"assignment", notification.AssignmentID,
			"driver", notification.DriverID,
			"kind", string(notification.Kind),
		)
		return nil
	}
	s.logger.InfoContext(
		ctx,
		"assignment push queued",
		"assignment", notification.AssignmentID,
		"version", notification.Version,
		"driver", notification.DriverID,
		"device", device.DeviceID,
		"kind", string(notification.Kind),
		"title", notification.Title(),
	)
	return nil
}
