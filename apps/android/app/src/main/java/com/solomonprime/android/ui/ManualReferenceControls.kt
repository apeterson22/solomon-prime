package com.solomonprime.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.solomonprime.android.tricorder.ManualReferenceDraft
import com.solomonprime.android.tricorder.ManualReferenceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ManualReferenceControls(store: ManualReferenceStore) {
  val state by store.state.collectAsState()
  var editing by remember { mutableStateOf(false) }

  Text(
    if (state.storageError) {
      "REFERENCE STORAGE UNAVAILABLE — EXISTING DATA PRESERVED"
    } else {
      "MANUAL REFERENCES: ${state.references.count { it != null }}/3 · UNVERIFIED"
    },
    style = mobileCaption2,
    color = SolomonPrimeTokens.TextSecondary,
  )
  Text(
    "EDIT MANUAL REFERENCES",
    modifier = Modifier.clickable(enabled = !state.storageError) { editing = true }.padding(vertical = 8.dp),
    style = mobileCaption1,
    color = SolomonPrimeTokens.Cyan,
  )
  if (editing) {
    ManualReferenceDialog(store = store, onClose = { editing = false })
  }
}

@Composable
private fun ManualReferenceDialog(store: ManualReferenceStore, onClose: () -> Unit) {
  val state by store.state.collectAsState()
  val scope = rememberCoroutineScope()
  var saving by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf(false) }
  var drafts by remember {
    mutableStateOf(state.references.map { point ->
      if (point == null) {
        ManualReferenceDraft()
      } else {
        ManualReferenceDraft(
          point.label,
          point.xMeters.toString(),
          point.yMeters.toString(),
          point.zMeters.toString(),
          point.uncertaintyMeters.toString(),
        )
      }
    })
  }

  fun update(index: Int, change: (ManualReferenceDraft) -> ManualReferenceDraft) {
    drafts = drafts.toMutableList().also { it[index] = change(it[index]) }
    error = false
  }

  AlertDialog(
    onDismissRequest = { if (!saving) onClose() },
    title = { Text("MANUAL PHONE REFERENCES") },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          "Assign each slot to a phone yourself. Enter measured coordinates in one local frame, in meters, and a positive uncertainty. These entries are unverified, stored only on this phone, and do not locate devices.",
          style = mobileCaption2,
        )
        drafts.forEachIndexed { index, draft ->
          Text("REFERENCE ${index + 1}", style = mobileCaption1)
          OutlinedTextField(
            value = draft.label,
            onValueChange = { value -> update(index) { it.copy(label = value) } },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("PHONE LABEL (MANUAL)", style = mobileCaption2) },
            singleLine = true,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ReferenceField("X (m)", draft.x, { value -> update(index) { it.copy(x = value) } }, Modifier.weight(1f))
            ReferenceField("Y (m)", draft.y, { value -> update(index) { it.copy(y = value) } }, Modifier.weight(1f))
          }
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ReferenceField("Z (m)", draft.z, { value -> update(index) { it.copy(z = value) } }, Modifier.weight(1f))
            ReferenceField("± (m)", draft.uncertainty, { value -> update(index) { it.copy(uncertainty = value) } }, Modifier.weight(1f))
          }
        }
        if (error) {
          Text("Save failed. Each reference must be blank or have a label, four finite values and positive uncertainty.", style = mobileCaption2)
        }
      }
    },
    confirmButton = {
      TextButton(
        enabled = !saving,
        onClick = {
          saving = true
          val pending = drafts
          scope.launch {
            val saved = withContext(Dispatchers.IO) { store.save(pending) }
            saving = false
            if (saved) onClose() else error = true
          }
        },
      ) { Text("SAVE") }
    },
    dismissButton = {
      TextButton(enabled = !saving, onClick = onClose) { Text("CANCEL") }
    },
  )
}

@Composable
private fun ReferenceField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier) {
  OutlinedTextField(
    value = value,
    onValueChange = onChange,
    modifier = modifier,
    label = { Text(label, style = mobileCaption2) },
    singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
  )
}
