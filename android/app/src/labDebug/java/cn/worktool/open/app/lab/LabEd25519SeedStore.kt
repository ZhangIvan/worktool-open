/* Copyright 2026 WorkTool-Open contributors. Apache-2.0; see repository LICENSE. */
package cn.worktool.open.app.lab

import android.content.Context
import cn.worktool.open.app.EncryptedSigningSeedStore

/** Same strict persistence as product, with the original isolated lab namespace. */
class LabEd25519SeedStore(context: Context) {
    private val storage = EncryptedSigningSeedStore(context, "lab_ed25519_seed", "lab_ed25519_seed_wrap")
    fun loadSeedHex(): String? = storage.loadSeedHex()
    fun saveSeedHex(seedHex: String) = storage.saveSeedHex(seedHex)
}
