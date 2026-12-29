package com.solomonprime.android.auto

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.solomonprime.android.NodeApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Android Auto CarAppService for SolomonPrime (IOT template category).
 * Routes all controller status, telemetry, and voice/chat queries transparently
 * through the phone's existing internet / Tailscale VPN connection via NodeRuntime.
 */
class SolomonPrimeCarAppService : CarAppService() {
  override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

  override fun onCreateSession(): Session = SolomonPrimeCarSession()
}

class SolomonPrimeCarSession : Session() {
  override fun onCreateScreen(intent: Intent): Screen = SolomonPrimeCarScreen(carContext)
}

class SolomonPrimeCarScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
  private val runtime = (carContext.applicationContext as NodeApp).runtime
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  init {
    lifecycle.addObserver(this)
  }

  override fun onCreate(owner: LifecycleOwner) {
    scope.launch {
      merge(
        runtime.statusText,
        runtime.controllerProbeStatus,
        runtime.remoteAddress,
        runtime.peerMesh.state,
        runtime.deviceKnowledgeBrain.state,
        runtime.chatMessages,
      ).collect {
        invalidate()
      }
    }
  }

  override fun onDestroy(owner: LifecycleOwner) {
    scope.cancel()
  }

  override fun onGetTemplate(): Template {
    val status = runtime.statusText.value.ifBlank { "Offline" }
    val probe = runtime.controllerProbeStatus.value
    val endpoint = runtime.remoteAddress.value ?: "Not configured"
    val mesh = runtime.peerMesh.state.value
    val brainCount = runtime.deviceKnowledgeBrain.state.value.records.size
    val lastAssistant =
      runtime.chatMessages.value
        .lastOrNull { it.role.equals("assistant", ignoreCase = true) }
        ?.content
        ?.firstOrNull { !it.text.isNullOrBlank() }
        ?.text
        ?.trim()
        ?.take(120)

    val listBuilder = ItemList.Builder()

    // 1. Live Controller / Tailscale VPN Status
    listBuilder.addItem(
      Row.Builder()
        .setTitle("Controller: $status")
        .addText("Link: $endpoint")
        .addText(probe.take(90))
        .setOnClickListener {
          runtime.refreshGatewayConnection()
          CarToast.makeText(carContext, "Refreshing SolomonPrime controller link", CarToast.LENGTH_SHORT).show()
        }
        .build(),
    )

    // 2. Quick Driving Briefing via Phone Internet / Tailscale VPN
    listBuilder.addItem(
      Row.Builder()
        .setTitle("Ask SolomonPrime Status Brief")
        .addText(lastAssistant ?: "Tap to request a concise status brief over phone VPN")
        .setOnClickListener {
          runtime.sendChat(
            message = "Give a concise 2-sentence driving status update of SolomonPrime, home nodes, and active alerts.",
            thinking = "off",
            attachments = emptyList(),
          )
          CarToast.makeText(carContext, "Requested status brief from SolomonPrime", CarToast.LENGTH_SHORT).show()
        }
        .build(),
    )

    // 3. Auto-Discovering Mesh & Edge Fleet Status
    val peerNames = mesh.connectedPeers.take(3).joinToString(", ") { it.name }.ifBlank { "None linked yet" }
    listBuilder.addItem(
      Row.Builder()
        .setTitle("Mesh Fleet: ${mesh.connectedPeers.size} linked (${if (mesh.serverActive) "ON" else "OFF"})")
        .addText("Peers: $peerNames")
        .setOnClickListener {
          if (mesh.serverActive) {
            runtime.peerMesh.stopAll()
            CarToast.makeText(carContext, "SolomonPrime Mesh stopped", CarToast.LENGTH_SHORT).show()
          } else {
            runtime.peerMesh.startMeshServer()
            CarToast.makeText(carContext, "SolomonPrime Auto-Mesh started", CarToast.LENGTH_SHORT).show()
          }
        }
        .build(),
    )

    // 4. Device Knowledge Brain Summary
    listBuilder.addItem(
      Row.Builder()
        .setTitle("Knowledge Brain: $brainCount mapped device(s)")
        .addText("Synced over phone internet / Tailscale VPN")
        .build(),
    )

    val actionStrip =
      ActionStrip.Builder()
        .addAction(
          Action.Builder()
            .setTitle("Refresh")
            .setOnClickListener {
              runtime.refreshGatewayConnection()
              invalidate()
            }
            .build(),
        )
        .build()

    return ListTemplate.Builder()
      .setTitle("SolomonPrime")
      .setHeaderAction(Action.APP_ICON)
      .setActionStrip(actionStrip)
      .setSingleList(listBuilder.build())
      .build()
  }
}
