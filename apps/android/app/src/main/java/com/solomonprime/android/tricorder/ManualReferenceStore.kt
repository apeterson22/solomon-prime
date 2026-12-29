package com.solomonprime.android.tricorder

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

data class ManualReference(
  val label: String,
  val xMeters: Double,
  val yMeters: Double,
  val zMeters: Double,
  val uncertaintyMeters: Double,
)

data class ManualReferenceDraft(
  val label: String = "",
  val x: String = "",
  val y: String = "",
  val z: String = "",
  val uncertainty: String = "",
)

data class ManualReferenceState(
  val references: List<ManualReference?> = List(3) { null },
  val storageError: Boolean = false,
)

class ManualReferenceStore(
  private val read: () -> String?,
  private val write: (String) -> Boolean,
) {
  private val _state = MutableStateFlow(load())
  val state: StateFlow<ManualReferenceState> = _state.asStateFlow()

  @Synchronized
  fun save(drafts: List<ManualReferenceDraft>): Boolean {
    if (_state.value.storageError || drafts.size != 3) return false
    val references =
      try {
        drafts.map { draft ->
          val fields = listOf(draft.x, draft.y, draft.z, draft.uncertainty).map { it.trim() }
          val label = draft.label.trim()
          if (label.isEmpty() && fields.all { it.isEmpty() }) {
            null
          } else {
            if (label.isEmpty() || label.length > 40) return false
            val values = fields.map { it.toDoubleOrNull() ?: return false }
            if (values.any { !it.isFinite() } || values[3] <= 0.0) return false
            ManualReference(label, values[0], values[1], values[2], values[3])
          }
        }
      } catch (_: IllegalArgumentException) {
        return false
      }
    val payload = buildJsonObject {
      put("version", JsonPrimitive(1))
      put("references", JsonArray(references.map { reference ->
        if (reference == null) JsonNull else buildJsonObject {
          put("label", JsonPrimitive(reference.label))
          put("x", JsonPrimitive(reference.xMeters))
          put("y", JsonPrimitive(reference.yMeters))
          put("z", JsonPrimitive(reference.zMeters))
          put("uncertainty", JsonPrimitive(reference.uncertaintyMeters))
        }
      }))
    }.toString()
    if (!runCatching { write(payload) }.getOrDefault(false)) return false
    _state.value = ManualReferenceState(references)
    return true
  }

  private fun load(): ManualReferenceState =
    try {
      val stored = read() ?: return ManualReferenceState()
      val root = Json.parseToJsonElement(stored) as? JsonObject ?: error("invalid reference data")
      if (root["version"]?.jsonPrimitive?.intOrNull != 1) error("unknown reference version")
      val items = root["references"] as? JsonArray ?: error("invalid references")
      if (items.size != 3) error("invalid reference count")
      ManualReferenceState(items.map { item ->
        if (item == JsonNull) {
          null
        } else {
          val obj = item as? JsonObject ?: error("invalid reference")
          val labelValue = obj["label"] as? JsonPrimitive ?: error("invalid reference label")
          if (!labelValue.isString) error("invalid reference label")
          val label = labelValue.content.trim()
          if (label.isEmpty() || label.length > 40) error("invalid reference label")
          val values = listOf("x", "y", "z", "uncertainty").map { key ->
            obj[key]?.jsonPrimitive?.doubleOrNull ?: error("invalid reference value")
          }
          if (values.any { !it.isFinite() } || values[3] <= 0.0) error("invalid uncertainty")
          ManualReference(label, values[0], values[1], values[2], values[3])
        }
      })
    } catch (_: Exception) {
      ManualReferenceState(storageError = true)
    }
}
