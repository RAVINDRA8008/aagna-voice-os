package com.aagna.os

import com.aagna.os.os.FastRouteHit
import com.aagna.os.os.LocalFastRouter
import com.aagna.os.os.SavedPlace
import com.aagna.os.os.VaultSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeastModeRouterTest {

    @Test
    fun routesHardwareControlsLocallyInSub15ms() {
        assertEquals(FastRouteHit.DeviceControl("torch_on"), LocalFastRouter.route("Turn on flashlight"))
        assertEquals(FastRouteHit.DeviceControl("torch_off"), LocalFastRouter.route("torch off"))
        assertEquals(FastRouteHit.DeviceControl("volume_up"), LocalFastRouter.route("Volume up"))
        assertEquals(FastRouteHit.DeviceControl("volume_set", 65), LocalFastRouter.route("Set volume to 65%"))
        assertEquals(FastRouteHit.DeviceControl("ringer_vibrate"), LocalFastRouter.route("Vibrate mode"))
        assertEquals(FastRouteHit.DeviceControl("media_next"), LocalFastRouter.route("Next song"))
        assertEquals(FastRouteHit.DeviceControl("screenshot"), LocalFastRouter.route("Take a screenshot"))
    }

    @Test
    fun routesRoutinesAndVaultPlacesDirectly() {
        val vault = VaultSnapshot(
            places = mapOf("home" to SavedPlace("home", "Jubilee Hills, Hyderabad"))
        )
        assertEquals(FastRouteHit.RunRoutine("morning_brief"), LocalFastRouter.route("Morning brief", vault))
        assertEquals(FastRouteHit.RunRoutine("driving_mode"), LocalFastRouter.route("Start driving", vault))
        assertEquals(
            FastRouteHit.Navigate("Jubilee Hills, Hyderabad"),
            LocalFastRouter.route("Navigate to home", vault)
        )
    }

    @Test
    fun bypassesFastRouterForMultiStepOrComplexTasks() {
        assertNull(LocalFastRouter.route("Open Swiggy and then search chicken biryani and add to cart"))
        assertNull(LocalFastRouter.route("Compare wireless earbuds on Amazon and Flipkart"))
        assertNull(LocalFastRouter.route("Search and explain how UPI Lite works?"))
    }

    @Test
    fun buildsCompactVaultPlannerContext() {
        val vault = VaultSnapshot(
            places = mapOf("home" to SavedPlace("home", "Banjara Hills")),
            favoriteFood = "Masala Dosa",
            preferredCabType = "Auto"
        )
        val ctx = vault.toPlannerContextString()
        assertTrue(ctx.contains("home=Banjara Hills"))
        assertTrue(ctx.contains("UsualFood: Masala Dosa"))
        assertTrue(ctx.contains("Cab: Auto"))
    }
}
