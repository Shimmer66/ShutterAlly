package dev.aicamera.app

import android.os.SystemClock
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.NoMatchingViewException
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText

internal fun openProfessionalSettings() {
    onView(withId(R.id.mode_more)).perform(click())
    onView(withText(R.string.camera_controls)).perform(scrollTo(), click())
    // The sheet opens after the Camera2 transition to professional controls completes.
    val deadline = SystemClock.elapsedRealtime() + 30_000
    while (true) {
        try {
            onView(withId(R.id.professional_drawer_handle)).check(matches(isDisplayed()))
            return
        } catch (missing: NoMatchingViewException) {
            if (SystemClock.elapsedRealtime() >= deadline) throw missing
            SystemClock.sleep(100)
        }
    }
}

internal fun openAssistantPreferences() {
    onView(withId(R.id.ai_toggle)).perform(androidx.test.espresso.action.ViewActions.longClick())
    onView(withId(R.id.assistant_more)).perform(click())
    onView(withText(R.string.assistant_preferences))
        .inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
}
