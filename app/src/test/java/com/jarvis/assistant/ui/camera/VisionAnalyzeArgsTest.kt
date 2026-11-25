package com.jarvis.assistant.ui.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionAnalyzeArgsTest {

    @Test
    fun parsesCanonicalSourcesAndDefaults() {
        val cam = VisionAnalyzeArgs.parseAndValidate("What plant is this?", "camera").getOrThrow()
        assertEquals("What plant is this?", cam.prompt)
        assertEquals(VisionAnalyzeArgs.Source.CAMERA, cam.source)
        assertEquals("back", cam.cameraFacing)

        val lastPhoto = VisionAnalyzeArgs.parseAndValidate("Read receipt total", "last_photo").getOrThrow()
        assertEquals(VisionAnalyzeArgs.Source.LAST_PHOTO, lastPhoto.source)

        val attached = VisionAnalyzeArgs.parseAndValidate("  ", "attached").getOrThrow()
        assertEquals(VisionAnalyzeArgs.Source.ATTACHED, attached.source)
        assertTrue(attached.prompt.isNotBlank())
    }

    @Test
    fun normalizesAliasesAndFrontCamera() {
        val front = VisionAnalyzeArgs.parseAndValidate("Check lighting", "front_camera", null).getOrThrow()
        assertEquals(VisionAnalyzeArgs.Source.CAMERA, front.source)
        assertEquals("front", front.cameraFacing)

        val gallery = VisionAnalyzeArgs.parseAndValidate("Describe photo", "gallery", "back").getOrThrow()
        assertEquals(VisionAnalyzeArgs.Source.LAST_PHOTO, gallery.source)

        val attachment = VisionAnalyzeArgs.parseAndValidate("Describe", "attachment", null).getOrThrow()
        assertEquals(VisionAnalyzeArgs.Source.ATTACHED, attachment.source)
    }

    @Test
    fun rejectsUnknownSourceOrInvalidCameraFacing() {
        assertTrue(VisionAnalyzeArgs.parseAndValidate("Check", "clipboard").isFailure)
        assertTrue(VisionAnalyzeArgs.parseAndValidate("Check", "camera", "left_side").isFailure)
    }
}
