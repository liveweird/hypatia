package ch.nokillswit.switches

import io.ktor.server.application.Application
import io.ktor.util.AttributeKey

/**
 * What a consumer of a switch asks, at every use and never once at the start: a switch counts from its next use
 * (`.claude/docs/integration-api.md` "Switch and authentication").
 */
fun interface AppSwitchGate {
    suspend fun isOn(switch: AppSwitch): Boolean
}

/** Test seam (`.claude/docs/testing.md`): an answer a test puts in place of the stored switches. Never set in production. */
internal val AppSwitchGateOverrideKey = AttributeKey<AppSwitchGate>("AppSwitchGateOverride")

/** The stored switches ([AppSwitchService]), unless a test put its own answer in their place. */
fun Application.appSwitchGate(): AppSwitchGate = attributes.getOrNull(AppSwitchGateOverrideKey) ?: attributes[AppSwitchServiceKey]
