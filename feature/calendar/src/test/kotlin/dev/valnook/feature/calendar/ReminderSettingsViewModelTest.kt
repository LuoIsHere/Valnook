package dev.valnook.feature.calendar

import dev.valnook.domain.reminder.ReminderSettings
import dev.valnook.domain.reminder.ReminderSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderSettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class FakeStore : ReminderSettingsStore {
        val state = MutableStateFlow(ReminderSettings())
        override val settings: Flow<ReminderSettings> = state
        override fun current(): ReminderSettings = state.value
        override suspend fun update(transform: (ReminderSettings) -> ReminderSettings) {
            state.value = transform(state.value)
        }
        override suspend fun clear() { state.value = ReminderSettings() }
    }

    @Test fun permission_denied_keeps_master_off_and_shows_notice() = runTest(dispatcher) {
        val store = FakeStore()
        val vm = ReminderSettingsViewModel(store, demoMode = false, initialPermissionGranted = false, initialIgnoringBattery = false)
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        advanceUntilIdle()

        vm.onPermissionResult(false)
        advanceUntilIdle()
        assertFalse(vm.state.value.settings.enabled)
        assertTrue(vm.state.value.permissionDeniedNotice)

        vm.onPermissionResult(true)
        advanceUntilIdle()
        assertTrue(vm.state.value.settings.enabled)
        assertFalse(vm.state.value.permissionDeniedNotice)
        assertTrue(vm.state.value.showBatteryHint)
        job.cancel()
    }

    @Test fun demo_mode_ignores_updates() = runTest(dispatcher) {
        val store = FakeStore()
        val vm = ReminderSettingsViewModel(store, demoMode = true, initialPermissionGranted = true, initialIgnoringBattery = false)
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        advanceUntilIdle()

        vm.setMasterEnabled(true)
        vm.setHideDetails(false)
        advanceUntilIdle()
        assertFalse(store.current().enabled)
        assertTrue(store.current().hideDetails)
        assertEquals(ReminderSettings.DEFAULT_TIME_MINUTES, store.current().timeMinutes)
        job.cancel()
    }
}
