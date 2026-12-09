package com.avestv.tv

import android.hardware.usb.UsbConstants
import com.avestv.protocol.AlbumInfo
import com.avestv.protocol.UploadMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvOptimizationLogicTest {

    @Test
    fun albumSummaryStateIncrementalUpdatesAndSelfMutationWindow() {
        val state = AlbumSummaryState()
        assertTrue(state.isDirty())
        assertNull(state.snapshotOrNull())

        state.replaceAll(
            listOf(
                AlbumInfo("Travel", 2, 100L, "p1"),
                AlbumInfo("Family", 1, 50L, "p2"),
            ),
        )
        val initial = state.snapshotOrNull()
        assertNotNull(initial)
        assertEquals(3, initial!!.second)
        assertFalse(state.isDirty())

        state.recordSave(
            albumName = "Family",
            photoId = "p3",
            dateModifiedSec = 200L,
            mode = UploadMode.APPEND,
            replaced = false,
            nowMs = 10_000L,
        )
        val updated = state.snapshotOrNull()!!
        assertEquals(4, updated.second)
        assertEquals("Family", updated.first[0].name)
        assertEquals(2, updated.first[0].photoCount)
        assertEquals("p3", updated.first[0].coverPhotoId)
        assertTrue(state.shouldIgnoreObserverChange(nowMs = 10_500L))
        assertFalse(state.shouldIgnoreObserverChange(nowMs = 12_000L))

        state.recordDeletePhoto(nowMs = 13_000L)
        assertTrue(state.isDirty())
        assertNull(state.snapshotOrNull())
    }

    @Test
    fun usbCandidateDeviceFiltersOutHubHidAndMassStorage() {
        assertTrue(
            UsbAoaHostManager.isCandidateUsbDevice(
                vendorId = 0x18D1,
                productId = 0x2D01,
                deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
                interfaceClasses = emptyList(),
            ),
        )
        assertFalse(
            UsbAoaHostManager.isCandidateUsbDevice(
                vendorId = 0x1234,
                productId = 0x5678,
                deviceClass = UsbConstants.USB_CLASS_HUB,
                interfaceClasses = listOf(UsbConstants.USB_CLASS_HUB),
            ),
        )
        assertFalse(
            UsbAoaHostManager.isCandidateUsbDevice(
                vendorId = 0x046D,
                productId = 0xC52B,
                deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
                interfaceClasses = listOf(UsbConstants.USB_CLASS_HID),
            ),
        )
        assertTrue(
            UsbAoaHostManager.isCandidateUsbDevice(
                vendorId = 0x18D1,
                productId = 0x4EE7,
                deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
                interfaceClasses = listOf(UsbConstants.USB_CLASS_VENDOR_SPEC),
            ),
        )
    }

    @Test
    fun uiReclaimPolicyGuardsExternalDialogsAndConfigChanges() {
        assertTrue(
            UiReclaimPolicy.shouldScheduleAutoReclaim(
                isFinishing = false,
                isChangingConfigurations = false,
                awaitingExternalDialog = false,
            ),
        )
        assertFalse(
            UiReclaimPolicy.shouldScheduleAutoReclaim(
                isFinishing = false,
                isChangingConfigurations = false,
                awaitingExternalDialog = true,
            ),
        )
        assertFalse(
            UiReclaimPolicy.shouldScheduleAutoReclaim(
                isFinishing = false,
                isChangingConfigurations = true,
                awaitingExternalDialog = false,
            ),
        )
        assertFalse(
            UiReclaimPolicy.shouldScheduleAutoReclaim(
                isFinishing = true,
                isChangingConfigurations = false,
                awaitingExternalDialog = false,
            ),
        )
    }

    @Test
    fun webUploadAssetWhitelistBlocksTvHtmlAndTraversal() {
        assertEquals("phone.html", ReceiverForegroundService.mapWebUploadAssetPath(""))
        assertEquals("phone.html", ReceiverForegroundService.mapWebUploadAssetPath("index.html"))
        assertEquals("phone.html", ReceiverForegroundService.mapWebUploadAssetPath("phone.html"))
        assertEquals("app.css", ReceiverForegroundService.mapWebUploadAssetPath("app.css"))
        assertEquals("api.js", ReceiverForegroundService.mapWebUploadAssetPath("api.js"))

        assertNull(ReceiverForegroundService.mapWebUploadAssetPath("tv.html"))
        assertNull(ReceiverForegroundService.mapWebUploadAssetPath("qr.js"))
        assertNull(ReceiverForegroundService.mapWebUploadAssetPath("../secret"))
        assertNull(ReceiverForegroundService.mapWebUploadAssetPath("sub/phone.html"))
    }

    @Test
    fun lanIpSortingPrefersCommonHomeSubnets() {
        val sorted = ReceiverForegroundService.sortPreferredLanIpv4s(
            listOf("172.16.0.5", "10.0.2.15", "192.168.1.25", "192.168.1.25"),
        )
        assertEquals(listOf("192.168.1.25", "10.0.2.15", "172.16.0.5"), sorted)
    }
}
