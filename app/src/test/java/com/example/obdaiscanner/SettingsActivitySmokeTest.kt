package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Экран настроек должен открываться без падений: регресс на lateinit/порядок инициализации. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsActivitySmokeTest {

    @Test
    fun opensAndShowsPidAndInitControls() {
        ApplicationProvider.getApplicationContext<Application>()
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        try {
            assertThat(activity.isFinishing).isFalse()
            val spinPidSet = activity.findViewById<android.widget.Spinner>(R.id.spinPidSet)
            assertThat(spinPidSet.adapter.count).isAtLeast(1)
            val spinElmInit = activity.findViewById<android.widget.Spinner>(R.id.spinElmInit)
            assertThat(spinElmInit.adapter.count).isAtLeast(3)
            assertThat(activity.findViewById<android.widget.TextView>(R.id.txtElmInitInfo).text.toString())
                .isNotEmpty()
        } finally {
            activity.finish()
        }
    }

    @Test
    fun reopensAfterPidSetSelected() {
        ApplicationProvider.getApplicationContext<Application>().let { PidSets.setSelected(it, "vaz_kwp") }
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        try {
            val spinPidSet = activity.findViewById<android.widget.Spinner>(R.id.spinPidSet)
            val index = (0 until spinPidSet.adapter.count)
                .firstOrNull { spinPidSet.getItemAtPosition(it).toString().contains("ВАЗ") }
            assertThat(index).isNotNull()
            assertThat(spinPidSet.selectedItemPosition).isEqualTo(index)
            assertThat(activity.findViewById<android.widget.TextView>(R.id.txtPidSetInfo).text.toString())
                .contains("PID")
        } finally {
            activity.finish()
            PidSets.setSelected(ApplicationProvider.getApplicationContext(), null)
        }
    }
}
