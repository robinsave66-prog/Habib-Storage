package com.habib.storage

import android.net.Uri
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedMediaPreviewSourceIdentityTest {
    @Test
    fun switchingVideoOrPdfUriProducesANewAndroidPreviewIdentity() {
        val firstVideo = previewMediaSourceKey(
            PreviewMediaSource.UriSource(Uri.parse("content://media/external/video/media/101"))
        )
        val nextVideo = previewMediaSourceKey(
            PreviewMediaSource.UriSource(Uri.parse("content://media/external/video/media/102"))
        )
        val firstPdf = previewMediaSourceKey(
            PreviewMediaSource.UriSource(Uri.parse("content://documents/document/201"))
        )
        val nextPdf = previewMediaSourceKey(
            PreviewMediaSource.UriSource(Uri.parse("content://documents/document/202"))
        )

        assertNotEquals(firstVideo, nextVideo)
        assertNotEquals(firstPdf, nextPdf)
    }
}
