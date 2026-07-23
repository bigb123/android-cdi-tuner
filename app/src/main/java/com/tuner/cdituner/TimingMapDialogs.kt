package com.tuner.cdituner

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tuner.cdituner.ui.theme.LocalGaugeColors
import com.tuner.cdituner.ui.theme.LocalGraphColors
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

/**
 * Dialog for saving the current timing map to the public catalog.
 *
 * UX: one text field for the name (pre-filled with [initialName]) and an
 * optional Notes field. If a file with that name already exists the primary
 * button switches from "Save" to "Update" (silent overwrite).
 *
 * @param initialName pre-filled name (e.g. last-used name)
 * @param initialNotes pre-filled notes
 * @param onDismiss called when the user cancels
 * @param onSave called with (name, notes) when the user confirms
 */
@Composable
fun SaveTimingMapDialog(
  initialName: String,
  initialNotes: String,
  onDismiss: () -> Unit,
  onSave: (name: String, notes: String) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var name by remember { mutableStateOf(initialName) }
  var notes by remember { mutableStateOf(initialNotes) }
  var existingNames by remember { mutableStateOf<Set<String>>(emptySet()) }

  // Load existing map names once so we can tell Save vs Update
  LaunchedEffect(Unit) {
    scope.launch {
      existingNames = TimingMapStorage.listMaps(context)
        .map { it.name.lowercase() }
        .toSet()
    }
  }

  val sanitized = TimingMapStorage.sanitizeName(name)
  val isValid = sanitized.isNotBlank()
  val willOverwrite = isValid && existingNames.contains(sanitized.lowercase())

  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(if (willOverwrite) "Update timing map" else "Save timing map")
    },
    text = {
      Column {
        OutlinedTextField(
          value = name,
          onValueChange = { name = it },
          label = { Text("Map name") },
          singleLine = true,
          isError = name.isNotBlank() && !isValid,
          modifier = Modifier.fillMaxWidth()
        )
        if (willOverwrite) {
          Spacer(modifier = Modifier.height(4.dp))
          Text(
            text = "⚠ A map named \"$sanitized\" already exists — it will be overwritten.",
            color = MaterialTheme.colorScheme.error,
            fontSize = 12.sp
          )
        }
        Spacer(modifier = Modifier.height(12.dp))
        OutlinedTextField(
          value = notes,
          onValueChange = { notes = it },
          label = { Text("Notes (optional)") },
          minLines = 2,
          maxLines = 4,
          modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = "Saved to Documents/${TimingMapStorage.CATALOG_DIR_NAME}/",
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          fontSize = 11.sp
        )
      }
    },
    confirmButton = {
      Button(
        enabled = isValid,
        onClick = { onSave(sanitized, notes.trim()) }
      ) {
        Text(if (willOverwrite) "Update" else "Save")
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text("Cancel") }
    }
  )
}

/**
 * Dialog that lists every saved map in the catalog. Tap a map to load &
 * apply it to the CDI (with a confirmation step). Also offers Delete.
 *
 * @param onDismiss called when the user closes the dialog
 * @param onApply called when the user wants the selected map applied to the CDI
 */
@Composable
fun LoadTimingMapDialog(
  onDismiss: () -> Unit,
  onApply: (TimingMapStorage.SavedTimingMap) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val graphColors = LocalGraphColors.current

  var maps by remember { mutableStateOf<List<TimingMapStorage.SavedMapMeta>>(emptyList()) }
  var loading by remember { mutableStateOf(true) }
  var confirmApply by remember { mutableStateOf<TimingMapStorage.SavedMapMeta?>(null) }
  var confirmDelete by remember { mutableStateOf<TimingMapStorage.SavedMapMeta?>(null) }
  var refreshTrigger by remember { mutableStateOf(0) }

  LaunchedEffect(refreshTrigger) {
    loading = true
    maps = TimingMapStorage.listMaps(context)
    loading = false
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Saved timing maps") },
    text = {
      Column(modifier = Modifier.fillMaxWidth()) {
        Text(
          text = "Documents/${TimingMapStorage.CATALOG_DIR_NAME}/",
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          fontSize = 11.sp
        )
        Spacer(modifier = Modifier.height(8.dp))

        when {
          loading -> {
            Text(
              text = "Loading…",
              modifier = Modifier.padding(16.dp)
            )
          }
          maps.isEmpty() -> {
            Text(
              text = "No saved maps yet.\n\nTap 💾 on the Timing screen to save the current map.",
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(16.dp)
            )
          }
          else -> {
            LazyColumn(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 400.dp)
            ) {
              items(maps, key = { it.name + it.savedAt }) { meta ->
                MapCatalogRow(
                  meta = meta,
                  onClick = { confirmApply = meta },
                  onDelete = { confirmDelete = meta }
                )
              }
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text("Close") }
    }
  )

  // Confirmation dialog for "Apply to CDI"
  confirmApply?.let { meta ->
    AlertDialog(
      onDismissRequest = { confirmApply = null },
      title = { Text("Apply to CDI?") },
      text = {
        Column {
          Text("\"${meta.name}\" will be written to the CDI, replacing the current timing map.")
          if (meta.notes.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
              text = meta.notes,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              fontSize = 12.sp
            )
          }
        }
      },
      confirmButton = {
        Button(
          colors = ButtonDefaults.buttonColors(containerColor = graphColors.unsafe),
          onClick = {
            val toApply = meta
            confirmApply = null
            scope.launch {
              val loaded = TimingMapStorage.load(context, toApply.location)
              if (loaded != null) {
                onApply(loaded)
                onDismiss()
              }
            }
          }
        ) {
          Text("Apply")
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmApply = null }) { Text("Cancel") }
      }
    )
  }

  // Confirmation dialog for delete
  confirmDelete?.let { meta ->
    AlertDialog(
      onDismissRequest = { confirmDelete = null },
      title = { Text("Delete map?") },
      text = { Text("\"${meta.name}\" will be permanently deleted.") },
      confirmButton = {
        Button(
          colors = ButtonDefaults.buttonColors(containerColor = graphColors.unsafe),
          onClick = {
            val toDelete = meta
            confirmDelete = null
            scope.launch {
              if (TimingMapStorage.delete(context, toDelete.location)) {
                refreshTrigger++
              }
            }
          }
        ) {
          Text("Delete")
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
      }
    )
  }
}

/**
 * A single row in the catalog: name, saved date, notes preview, and a mini
 * sparkline of the timing curve.
 */
@Composable
private fun MapCatalogRow(
  meta: TimingMapStorage.SavedMapMeta,
  onClick: () -> Unit,
  onDelete: () -> Unit
) {
  val gaugeColors = LocalGaugeColors.current
  val graphColors = LocalGraphColors.current

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable { onClick() }
      .padding(vertical = 8.dp, horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    // Mini sparkline
    TimingSparkline(
      points = meta.points,
      color = graphColors.safe,
      modifier = Modifier
        .width(72.dp)
        .height(40.dp)
        .background(
          color = gaugeColors.labelText.copy(alpha = 0.06f),
          shape = RoundedCornerShape(4.dp)
        )
        .padding(4.dp)
    )
    Spacer(modifier = Modifier.width(12.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = meta.name,
        fontWeight = FontWeight.SemiBold,
        color = gaugeColors.labelText,
        fontSize = 15.sp,
        maxLines = 1
      )
      if (meta.savedAt.isNotBlank()) {
        Text(
          text = meta.savedAt.formatSavedAtForDisplay(),
          color = gaugeColors.labelText.copy(alpha = 0.6f),
          fontSize = 11.sp,
          maxLines = 1
        )
      }
      if (meta.notes.isNotBlank()) {
        Text(
          text = meta.notes,
          color = gaugeColors.labelText.copy(alpha = 0.7f),
          fontSize = 12.sp,
          maxLines = 1
        )
      }
    }
    // Delete icon button (as text emoji to keep things lightweight)
    Box(
      modifier = Modifier
        .padding(start = 4.dp)
        .clickable { onDelete() }
        .padding(8.dp)
    ) {
      Text(text = "🗑", fontSize = 20.sp)
    }
  }
}

/**
 * Small line chart showing a timing curve. Used in the catalog row to give
 * the user a visual preview of each saved map.
 */
@Composable
private fun TimingSparkline(
  points: List<TimingPoint>,
  color: Color,
  modifier: Modifier = Modifier
) {
  if (points.isEmpty()) {
    Box(modifier = modifier)
    return
  }
  Canvas(modifier = modifier) {
    val w = size.width
    val h = size.height
    val minRpm = points.first().rpm.toFloat()
    val maxRpm = points.last().rpm.toFloat().coerceAtLeast(minRpm + 1f)
    val minT = 0f
    val maxT = 50f
    val path = Path()
    points.forEachIndexed { i, p ->
      val x = ((p.rpm - minRpm) / (maxRpm - minRpm)) * w
      val y = h - ((p.timingDegrees - minT) / (maxT - minT)) * h
      if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(
      path = path,
      color = color,
      style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
    )
  }
}

/**
 * Format an ISO-8601 timestamp stored in the JSON for display in the catalog
 * list. Best-effort: if parsing fails, return the raw string.
 */
private fun String.formatSavedAtForDisplay(): String {
  return try {
    // Minimal, locale-free reformat: "2026-05-09T21:15:00+07:00" -> "2026-05-09 21:15"
    val t = indexOf('T')
    if (t <= 0) return this
    val date = substring(0, t)
    val timePart = substring(t + 1)
    val hhmm = timePart.take(5)
    "$date $hhmm"
  } catch (_: Throwable) {
    this
  }
}
