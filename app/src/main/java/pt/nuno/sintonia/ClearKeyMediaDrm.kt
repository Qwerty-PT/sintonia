package pt.nuno.sintonia

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm

/**
 * ClearKey é desencriptado por software: nunca precisa de descodificador "seguro".
 * Alguns aparelhos antigos (ex.: tablets MediaTek com Android 6) dizem que precisa, e o
 * descodificador seguro (OMX.MTK.VIDEO.DECODER.AVC.secure) não arranca → DECODER_INIT_FAILED.
 * Aqui respondemos sempre "não precisa", para usar o descodificador normal.
 */
@OptIn(UnstableApi::class)
class ClearKeyMediaDrm(private val inner: ExoMediaDrm) : ExoMediaDrm by inner {

    override fun requiresSecureDecoder(sessionId: ByteArray, mimeType: String): Boolean = false

    override fun setPlayerIdForSession(sessionId: ByteArray, playerId: PlayerId) =
        inner.setPlayerIdForSession(sessionId, playerId)

    override fun removeOfflineLicense(keySetId: ByteArray) = inner.removeOfflineLicense(keySetId)

    override fun getOfflineLicenseKeySetIds(): List<ByteArray> = inner.offlineLicenseKeySetIds

    companion object {
        val PROVIDER = ExoMediaDrm.Provider { uuid -> ClearKeyMediaDrm(FrameworkMediaDrm.DEFAULT_PROVIDER.acquireExoMediaDrm(uuid)) }
    }
}
