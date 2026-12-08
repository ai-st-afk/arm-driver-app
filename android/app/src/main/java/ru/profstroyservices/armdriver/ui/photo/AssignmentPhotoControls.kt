package ru.profstroyservices.armdriver.ui.photo

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import ru.profstroyservices.armdriver.data.repository.PhotoKind
import ru.profstroyservices.armdriver.ui.camera.CapturePhotos
import ru.profstroyservices.armdriver.ui.camera.PhotoCaptureRequest
import ru.profstroyservices.armdriver.ui.camera.rememberCameraAccess

@Composable
fun AssignmentPhotoControls(
    requiredKind: PhotoKind,
    viewModel: AssignmentPhotoViewModel = hiltViewModel()
) {
    val completed by viewModel.completed.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val notice by viewModel.notice.collectAsState()
    var pendingKind by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(pendingKind, busy) {
        val release = if (pendingKind != null || busy) viewModel.holdUpdates() else null
        onDispose { release?.invoke() }
    }

    val camera = rememberLauncherForActivityResult(CapturePhotos()) { result ->
        val kind = pendingKind?.let(PhotoKind::fromCode)
        pendingKind = null
        if (kind != null) viewModel.submitCamera(kind, result)
        else result.photos.forEach { java.io.File(it.path).delete() }
    }
    val requestCamera = rememberCameraAccess(onDenied = {
        viewModel.cameraDenied()
        cameraDenied = true
        pendingKind = null
    })

    Column(modifier = Modifier.fillMaxWidth()) {
        val stage = if (requiredKind == PhotoKind.VEHICLE_KEYS) "после выдачи ключей" else "перед медиком"
        if (requiredKind in completed) {
            Text("Фото машины $stage: четыре стороны сохранены", color = MaterialTheme.colorScheme.primary)
        } else {
            Text("Обязательно сфотографируйте машину с четырёх сторон $stage.", color = MaterialTheme.colorScheme.error)
            Button(
                onClick = {
                    viewModel.cameraRequested(requiredKind)
                    pendingKind = requiredKind.code
                    requestCamera {
                        cameraDenied = false
                        camera.launch(PhotoCaptureRequest(requiredKind.code, 0, viewModel.assignmentId))
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(64.dp)
            ) { Text("Снять 4 стороны машины") }
        }
        if (cameraDenied) {
            Text("Разрешите доступ к камере в настройках телефона.", color = MaterialTheme.colorScheme.error)
        }
        notice?.let { Text(it, modifier = Modifier.padding(top = 8.dp)) }
    }
}
