package ch.nokillswit.switches

import io.ktor.server.application.Application
import io.ktor.util.AttributeKey

/** A switch as one read found it; [changedAt] (epoch millis) is null where it was never changed, or nobody can tell. */
data class AppSwitchNow(val on: Boolean, val changedAt: Long?)

/**
 * What a consumer of a switch asks, at every use and never once at the start: a switch counts from its next use
 * (`.claude/docs/integration-api.md` "Switch and authentication").
 */
fun interface AppSwitchGate {
    suspend fun isOn(switch: AppSwitch): Boolean

    /** [isOn] and since when, from one read, for who counts time from the change (the telemetry's stale rule). */
    suspend fun current(switch: AppSwitch): AppSwitchNow = AppSwitchNow(isOn(switch), changedAt = null)
}

/** Test seam (`.claude/docs/testing.md`): an answer a test puts in place of the stored switches. Never set in production. */
internal val AppSwitchGateOverrideKey = AttributeKey<AppSwitchGate>("AppSwitchGateOverride")

/** The stored switches ([AppSwitchService]), unless a test put its own answer in their place. */
fun Application.appSwitchGate(): AppSwitchGate = attributes.getOrNull(AppSwitchGateOverrideKey) ?: attributes[AppSwitchServiceKey]
