package ch.nokillswit.switches

import kotlinx.serialization.Serializable

/** What an administrator turns on and off while the application runs. The name is the row of `app_switches` and the word of the API. */
@Serializable
enum class AppSwitch { AGENT_ACCESS, TELEMETRY }

/** One switch as an administrator is told of it; [updatedAt] and [updatedByName] are null where it was never changed. */
@Serializable
data class AppSwitchState(val name: AppSwitch, val enabled: Boolean, val updatedAt: Long?, val updatedByName: String?)

/** Every switch: unpaged, as there are as many as [AppSwitch] has. */
@Serializable
data class AppSwitchList(val items: List<AppSwitchState>)

@Serializable
data class AppSwitchRequest(val enabled: Boolean)
