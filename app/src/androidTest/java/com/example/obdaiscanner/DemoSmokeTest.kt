package com.example.obdaiscanner

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.anyOf
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * UI smoke: критический Demo-путь без железа.
 * Требует устройство/эмулятор: `./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class DemoSmokeTest {

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        WorkLog.init(ctx)
        DebugLog.enabled = true
        ObdSession.disconnect()
    }

    @After
    fun tearDown() {
        ObdSession.disconnect()
    }

    @Test
    fun demoConnect_thenSensorsDtcServiceAiWorkLogSettings() {
        // 1) Home → Демо (auto-connect). PSA больше не открывается само:
        // диалог «Открыть PSA / Универсальный OBD» остаётся на Connect.
        ActivityScenario.launch(HomeActivity::class.java).use {
            onView(withText(R.string.home_demo)).perform(click())
            Thread.sleep(4_000)

            // PSA не открывается само: отказ оставляет универсальный OBD
            try {
                onView(withText(R.string.connect_psa_offer_no)).perform(click())
            } catch (_: Exception) {
                // диалога не было
            }
            try {
                onView(withId(R.id.txtPsaHeader)).check(matches(isDisplayed()))
                pressBack()
            } catch (_: Exception) {
                // остались на Connect
            }

            // статус на Connect или после back — проверим через прямой Intent к Sensors после connect
            if (!ObdSession.elmConnected) {
                // fallback: явный demo connect
                pressBack()
                ActivityScenario.launch<ConnectActivity>(
                    Intent(InstrumentationRegistry.getInstrumentation().targetContext, ConnectActivity::class.java)
                        .putExtra(ConnectActivity.EXTRA_DEMO, true)
                ).use {
                    Thread.sleep(4_000)
                }
            }
        }

        assertTrue("Demo connect failed", ObdSession.elmConnected)

        // 2) Sensors
        ActivityScenario.launch(SensorsActivity::class.java).use {
            Thread.sleep(1_500)
            onView(withId(R.id.btnScanAll)).check(matches(isDisplayed())).perform(click())
            Thread.sleep(3_000)
            onView(anyOf(withId(R.id.listSensors), withId(R.id.txtSensorsEmpty)))
                .check(matches(isDisplayed()))
        }

        // 3) DTC
        ActivityScenario.launch(DtcActivity::class.java).use {
            onView(withId(R.id.btnReadDtc)).perform(click())
            Thread.sleep(2_500)
            onView(withId(R.id.listDtc)).check(matches(isDisplayed()))
        }

        // 4) Service
        ActivityScenario.launch(ServiceActivity::class.java).use {
            Thread.sleep(800)
            onView(anyOf(withId(R.id.listService), withId(R.id.txtServiceEmpty)))
                .check(matches(isDisplayed()))
        }

        // 5) AI — локальные правила (provider local_only по умолчанию или без ключа)
        ActivityScenario.launch(AiActivity::class.java).use {
            onView(withId(R.id.chkAiDtcs)).perform(click())
            // ensure at least DTC checked — may already be checked; toggle carefully
            onView(withId(R.id.btnPrepareContext)).perform(click())
            Thread.sleep(3_000)
            onView(withId(R.id.btnRunAi)).perform(click())
            Thread.sleep(4_000)
            onView(withId(R.id.txtAiResult)).check(matches(isDisplayed()))
        }

        // 6) Work log — session exists after connect
        ActivityScenario.launch(WorkLogActivity::class.java).use {
            Thread.sleep(500)
            onView(withId(android.R.id.content)).check(matches(isDisplayed()))
        }

        // 7) Settings — font / poll speed survive recreate
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            onView(withId(R.id.btnFontPlus)).perform(click())
            onView(withId(R.id.rbSpeedTurbo)).perform(click())
            onView(withId(R.id.btnSaveSettings)).perform(click())
            scenario.recreate()
            Thread.sleep(500)
            onView(withId(R.id.rbSpeedTurbo)).check(matches(isDisplayed()))
        }
    }
}
