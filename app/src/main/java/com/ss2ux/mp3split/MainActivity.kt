package com.ss2ux.mp3split

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private const val SEGMENT_SECONDS = 30 * 60   // 30분
/** 분할 결과를 저장할 폴더명 (원본과 같은 위치) */
private const val OUTPUT_FOLDER_NAME = "분할mp3"

private val AUDIO_PERMISSION =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppRoot()
                }
            }
        }
    }
}

@Composable
fun AppRoot() {
    val ctx = LocalContext.current
    var hasAudioPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, AUDIO_PERMISSION) == PackageManager.PERMISSION_GRANTED)
    }
    var hasManagePerm by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true
        )
    }

    val audioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasAudioPerm = it
    }
    val manageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        hasManagePerm = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true
    }

    LaunchedEffect(Unit) {
        if (!hasAudioPerm) audioLauncher.launch(AUDIO_PERMISSION)
    }

    when {
        !hasAudioPerm -> {
            PermissionScreen(
                message = "음악 파일을 읽으려면 권한이 필요해요.",
                onRequest = { audioLauncher.launch(AUDIO_PERMISSION) }
            )
        }
        !hasManagePerm -> {
            PermissionScreen(
                message = "원본 파일 위치에 '분할mp3' 폴더를 만들고 저장하려면\n모든 파일 액세스 권한이 필요해요.",
                buttonText = "권한 설정 열기",
                onRequest = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:${ctx.packageName}")
                        }
                        manageLauncher.launch(intent)
                    }
                }
            )
        }
        else -> SplitScreen()
    }
}

@Composable
fun PermissionScreen(
    message: String,
    buttonText: String = "권한 허용",
    onRequest: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(message, fontSize = 16.sp, lineHeight = 24.sp)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequest) {
            Text(buttonText)
        }
    }
}

data class LongMp3(
    val path: String,          // 절대 경로 (FFmpeg용)
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long
)

@Composable
fun SplitScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var files by remember { mutableStateOf<List<LongMp3>>(emptyList()) }
    var scanning by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<LongMp3?>(null) }
    var splitting by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var progressText by remember { mutableStateOf("") }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var resolvingPicker by remember { mutableStateOf(false) }

    // 사용자가 직접 파일 선택
    val pickFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            resolvingPicker = true
            lastResult = null
            val item = withContext(Dispatchers.IO) { resolveUriToLongMp3(ctx, uri) }
            resolvingPicker = false
            if (item == null) {
                Toast.makeText(ctx, "파일을 열 수 없거나 길이를 알 수 없습니다.", Toast.LENGTH_LONG).show()
            } else if (item.durationMs <= SEGMENT_SECONDS * 1000L) {
                Toast.makeText(
                    ctx,
                    "30분 이하 파일입니다 (${formatDuration(item.durationMs)}). 분할할 필요가 없어요.",
                    Toast.LENGTH_LONG
                ).show()
                // 그래도 선택은 가능하도록 둠
                selected = item
                files = listOf(item)
            } else {
                selected = item
                // 목록에 없으면 맨 앞에 추가
                files = listOf(item) + files.filter { it.path != item.path }
            }
        }
    }

    fun scanDownloadsOnly() {
        scope.launch {
            scanning = true
            lastResult = null
            files = withContext(Dispatchers.IO) { scanLongMp3sInDownloads(ctx) }
            scanning = false
            if (files.isEmpty()) {
                Toast.makeText(ctx, "Download 폴더에 30분 넘는 MP3가 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                // 이전에 고른 파일이 목록에 없으면 선택 해제
                if (selected != null && files.none { it.path == selected!!.path }) {
                    selected = null
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 상단 바
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "30분 단위 음원 분할",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
        }

        Text(
            "파일을 직접 선택하거나, Download 폴더에서만 검색할 수 있습니다.\n" +
                "분할 결과는 원본과 같은 위치의 「분할mp3」 폴더에 저장되며, 원본은 절대 수정·삭제되지 않습니다.",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            lineHeight = 18.sp
        )

        // 파일 선택 / Download 검색 버튼
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { pickFileLauncher.launch("audio/*") },
                enabled = !scanning && !splitting && !resolvingPicker,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text("파일 선택")
            }
            OutlinedButton(
                onClick = { scanDownloadsOnly() },
                enabled = !scanning && !splitting && !resolvingPicker,
                modifier = Modifier.weight(1f)
            ) {
                if (scanning) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(6.dp))
                    Text("검색 중…")
                } else {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Download 검색")
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(top = 8.dp))

        if (resolvingPicker) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("선택한 파일 확인 중…", color = Color.Gray)
                }
            }
        } else if (files.isEmpty() && !scanning) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.MusicNote, null, Modifier.size(48.dp), tint = Color.Gray)
                    Spacer(Modifier.height(12.dp))
                    Text("파일을 선택하거나 Download 폴더를 검색하세요", color = Color.Gray, fontSize = 14.sp)
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(files, key = { it.path }) { item ->
                    FileCard(
                        item = item,
                        selected = selected?.path == item.path,
                        enabled = !splitting,
                        onClick = { selected = item }
                    )
                }
            }
        }

        // 하단 분할 영역
        selected?.let { sel ->
            HorizontalDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(16.dp)
            ) {
                Text(
                    sel.displayName,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "길이 ${formatDuration(sel.durationMs)} · ${formatSize(sel.sizeBytes)}",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val parts = calcParts(sel.durationMs)

                if (parts.size <= 1) {
                    Text(
                        "30분 이하라 분할할 구간이 없습니다.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                } else {
                    Text(
                        "→ ${parts.size}개 파일로 분할 (${parts.joinToString(", ") { formatDuration(it * 1000L) }})",
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    Text(
                        "저장 예: ${File(sel.displayName).nameWithoutExtension}_분할1.mp3 …",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(12.dp))

                if (splitting) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        progressText,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                } else {
                    Button(
                        onClick = {
                            if (parts.size <= 1) {
                                Toast.makeText(ctx, "분할할 구간이 없습니다.", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            scope.launch {
                                splitting = true
                                progress = 0f
                                progressText = "준비 중…"
                                lastResult = null
                                val result = try {
                                    splitMp3(sel) { current, total, msg ->
                                        progress = if (total > 0) current.toFloat() / total else 0f
                                        progressText = msg
                                    }
                                } catch (t: Throwable) {
                                    "오류: ${t.javaClass.simpleName}: ${t.message ?: "알 수 없음"}"
                                }
                                splitting = false
                                lastResult = result
                                Toast.makeText(ctx, result.take(200), Toast.LENGTH_LONG).show()
                            }
                        },
                        enabled = parts.size > 1,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("분할 시작")
                    }
                }

                lastResult?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        it,
                        fontSize = 13.sp,
                        color = if (it.startsWith("완료")) Color(0xFF2E7D32) else Color(0xFFC62828)
                    )
                }
            }
        }
    }
}

@Composable
fun FileCard(
    item: LongMp3,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected)
                MaterialTheme.colorScheme.primaryContainer
            else
                MaterialTheme.colorScheme.surfaceVariant
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (selected) 4.dp else 1.dp)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.AudioFile,
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = if (selected) MaterialTheme.colorScheme.primary else Color.Gray
            )
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    item.displayName,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${formatDuration(item.durationMs)} · ${formatSize(item.sizeBytes)}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    item.path.substringBeforeLast('/').substringAfterLast('/'),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (selected) {
                Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** 30분 단위 파트 초 수 리스트 (마지막은 나머지) */
fun calcParts(durationMs: Long): List<Int> {
    val totalSec = (durationMs / 1000).toInt()
    if (totalSec <= 0) return emptyList()
    val parts = mutableListOf<Int>()
    var remaining = totalSec
    while (remaining > 0) {
        val take = minOf(SEGMENT_SECONDS, remaining)
        parts.add(take)
        remaining -= take
    }
    return parts
}

fun formatDuration(ms: Long): String {
    val sec = (ms / 1000).toInt()
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

fun formatSize(bytes: Long): String {
    return when {
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
        else -> "%.0f KB".format(bytes / 1000.0)
    }
}

/**
 * Download 폴더에서만 30분 넘는 MP3 검색.
 * (버튼으로만 호출 — 앱 시작 시 자동 검색하지 않음)
 */
fun scanLongMp3sInDownloads(ctx: Context): List<LongMp3> {
    val result = mutableListOf<LongMp3>()
    try {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.RELATIVE_PATH
        )
        val selection = "${MediaStore.Audio.Media.DURATION} > ? AND " +
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(
            (SEGMENT_SECONDS * 1000L).toString(),
            "Download%"
        )

        ctx.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
            val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val iData = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

            while (c.moveToNext()) {
                val name = c.getString(iName) ?: continue
                if (!name.lowercase().endsWith(".mp3")) continue
                val path = c.getString(iData) ?: continue
                val dur = c.getLong(iDur)
                val size = c.getLong(iSize)
                if (dur > SEGMENT_SECONDS * 1000L && File(path).exists()) {
                    result.add(LongMp3(path, name, dur, size))
                }
            }
        }
    } catch (_: Exception) {
        // 권한/미디어스토어 오류 시 빈 목록
    }
    return result.sortedByDescending { it.durationMs }
}

/**
 * 파일 선택기 Uri → LongMp3.
 * MANAGE_EXTERNAL_STORAGE 가 있으면 실제 경로를 우선 사용하고,
 * 없으면 캐시에 복사한 뒤 그 경로를 사용한다.
 * 원본 파일은 절대 수정하지 않는다.
 */
fun resolveUriToLongMp3(ctx: Context, uri: Uri): LongMp3? {
    return try {
        val displayName = queryDisplayName(ctx, uri) ?: "audio.mp3"
        val sizeBytes = querySize(ctx, uri)

        // 1) MediaStore DATA 경로 시도
        var realPath: String? = null
        if (uri.scheme == "content") {
            ctx.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) realPath = c.getString(idx)
                }
            }
        } else if (uri.scheme == "file") {
            realPath = uri.path
        }

        val resolvedPath: String? = realPath?.takeIf { File(it).exists() }
        val path: String = if (resolvedPath != null) {
            resolvedPath
        } else {
            // 캐시에 복사 (원본은 건드리지 않음)
            val cacheFile = File(ctx.cacheDir, "picked_${System.currentTimeMillis()}_$displayName")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(cacheFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null
            cacheFile.absolutePath
        }

        val durationMs = getDurationMs(path) ?: return null
        val size = if (sizeBytes > 0) sizeBytes else File(path).length()
        LongMp3(path, displayName, durationMs, size)
    } catch (e: Exception) {
        null
    }
}

private fun queryDisplayName(ctx: Context, uri: Uri): String? {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return c.getString(idx)
        }
    }
    return uri.lastPathSegment
}

private fun querySize(ctx: Context, uri: Uri): Long {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val idx = c.getColumnIndex(OpenableColumns.SIZE)
            if (idx >= 0) return c.getLong(idx)
        }
    }
    return 0L
}

private fun getDurationMs(path: String): Long? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
    } catch (e: Exception) {
        null
    } finally {
        try {
            retriever.release()
        } catch (_: Exception) {
        }
    }
}

/**
 * 실제 분할 수행 (suspend).
 * - 원본 파일은 절대 삭제·수정·덮어쓰지 않음 (-c copy 로 새 파일만 생성)
 * - 원본과 같은 위치에 「분할mp3」 폴더를 만들고
 *   `{원본이름}_분할1.mp3`, `{원본이름}_분할2.mp3` … 로 저장
 *
 * onProgress 는 메인 스레드에서 호출된다.
 * @return 성공/실패 메시지
 */
suspend fun splitMp3(
    item: LongMp3,
    onProgress: (Int, Int, String) -> Unit
): String {
    val src = File(item.path)
    if (!src.exists()) return "오류: 원본 파일을 찾을 수 없습니다."

    val parent = src.parentFile ?: return "오류: 부모 폴더를 알 수 없습니다."
    // 캐시에서 온 파일이면 저장 위치를 공용 Download 로 둔다
    val outParent = if (parent.absolutePath.contains("${File.separator}cache")) {
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    } else {
        parent
    }
    val outDir = File(outParent, OUTPUT_FOLDER_NAME)
    val mkdirOk = withContext(Dispatchers.IO) {
        outDir.exists() || outDir.mkdirs()
    }
    if (!mkdirOk) {
        return "오류: '$OUTPUT_FOLDER_NAME' 폴더를 만들 수 없습니다. 권한을 확인하세요."
    }

    // 파일명에 쓸 수 없는 문자 제거
    val rawBase = src.nameWithoutExtension
        .replace(Regex("^picked_\\d+_"), "")
        .ifBlank { File(item.displayName).nameWithoutExtension }
    val baseName = rawBase.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "audio" }

    val parts = calcParts(item.durationMs)
    if (parts.isEmpty()) return "오류: 길이를 알 수 없습니다."
    if (parts.size <= 1) return "오류: 분할할 구간이 없습니다 (30분 이하)."

    var startSec = 0
    for ((index, lenSec) in parts.withIndex()) {
        val partNum = index + 1
        // 예: song_분할1.mp3, song_분할2.mp3
        val outName = "${baseName}_분할${partNum}.mp3"
        val outFile = File(outDir, outName)

        withContext(Dispatchers.Main) {
            onProgress(partNum - 1, parts.size, "[$partNum/${parts.size}] $outName 생성 중…")
        }

        // 인자 배열로 넘겨 경로 공백/한글 따옴표 문제를 피함. 원본은 읽기만 함.
        val args = arrayOf(
            "-y",
            "-ss", startSec.toString(),
            "-i", src.absolutePath,
            "-t", lenSec.toString(),
            "-c", "copy",
            "-map_metadata", "0",
            outFile.absolutePath
        )

        val session = try {
            withContext(Dispatchers.IO) {
                FFmpegKit.executeWithArguments(args)
            }
        } catch (t: Throwable) {
            return "오류 (파트 $partNum): FFmpeg 실행 실패\n${t.javaClass.simpleName}: ${t.message}"
        }

        if (!ReturnCode.isSuccess(session.returnCode)) {
            val log = try {
                session.allLogsAsString.takeLast(400)
            } catch (_: Throwable) {
                "(로그 없음)"
            }
            return "오류 (파트 $partNum): FFmpeg 실패 (code=${session.returnCode})\n$log"
        }
        startSec += lenSec
        withContext(Dispatchers.Main) {
            onProgress(partNum, parts.size, "[$partNum/${parts.size}] $outName 완료")
        }
    }

    return "완료! ${parts.size}개 파일이\n${outDir.absolutePath}\n에 저장되었습니다.\n원본은 변경되지 않았습니다."
}
