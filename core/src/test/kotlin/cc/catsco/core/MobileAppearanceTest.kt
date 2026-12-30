package cc.catsco.core

import org.junit.Assert.assertEquals
import org.junit.Test

class MobileAppearanceTest {
    @Test fun newInstallsStartSunnyAndExistingAccountsKeepTheOldDefault() {
        assertEquals("qingjian", MobileAppearance.restore(null, false))
        assertEquals("system", MobileAppearance.restore(null, true))
        assertEquals("system", MobileAppearance.restore("unknown", true))
    }

    @Test fun explicitChoicesSurviveLoginLogoutAndUpgrade() {
        for (mode in listOf("system", "light", "dark", "qingjian", "rain", "dusk", "night")) {
            assertEquals(mode, MobileAppearance.restore(mode, true))
            assertEquals(mode, MobileAppearance.restore(mode, false))
        }
    }

    @Test fun onlyWeatherCanBeRestoredWhenReturningToQingjian() {
        assertEquals("qingjian", MobileAppearance.lastWeather(null))
        assertEquals("qingjian", MobileAppearance.lastWeather("dark"))
        assertEquals("rain", MobileAppearance.lastWeather("rain"))
    }
}
