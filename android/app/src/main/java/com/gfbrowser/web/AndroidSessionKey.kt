package com.gfbrowser.web

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.gfbrowser.core.BrowserSessionKeyProvider
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** App/installation-scoped non-exportable key; uninstall removes the key. */
internal class AndroidSessionKey : BrowserSessionKeyProvider {
    override fun get(createIfMissing: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(ALIAS, null) as? SecretKey
        if (existing != null || !createIfMissing) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }

    private companion object { const val ALIAS = "gf.browser.navigation.session.v1" }
}
