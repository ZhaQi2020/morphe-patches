/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/1823
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.proxy

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patches.music.misc.extension.hooks.YouTubeMusicApplicationInitFingerprint
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.playservice.is_9_20_or_greater
import app.morphe.patches.music.misc.playservice.versionCheckPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.shared.MusicActivityOnCreateFingerprint
import app.morphe.patches.shared.misc.proxy.EXTENSION_CLASS
import app.morphe.patches.shared.misc.proxy.baseNetworkProxyPatch

private const val LOCAL_PROXY_HOST_CLASS =
    "Lapp/morphe/extension/music/patches/localproxy/ProxyHost;"

private const val PROMPT_CLASS =
    "Lapp/morphe/extension/music/patches/localproxy/ProxySetupPrompt;"

val networkProxyPatch = baseNetworkProxyPatch(
    preferenceScreen = PreferenceScreen.MISC,
    targetUsesProxyListInt = {
        is_9_20_or_greater
    },
    block = {
        dependsOn(
            sharedExtensionPatch,
            settingsPatch,
            versionCheckPatch
        )

        compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)
    },
    executeBlock = {
        arrayOf(
            YouTubeMusicApplicationInitFingerprint,
            MusicActivityOnCreateFingerprint
        ).forEach { fingerprint ->
            fingerprint.method.addInstruction(
                0,
                "invoke-static { }, $EXTENSION_CLASS->initialize()V"
            )
            // Network proxy 一开就同时拉起内置代理，避免漏勾 Local proxy host 后端口无人监听。
            // ProxyHost.start() 自身幂等，与 Local proxy host 补丁同时启用也只会启动一次。
            fingerprint.method.addInstruction(
                1,
                "invoke-static { }, $LOCAL_PROXY_HOST_CLASS->start()V"
            )
        }

        // 订阅引导只挂在 Activity onCreate：Application init 阶段还没有 Activity，
        // 挂在那里会白白耗尽重试次数，导致真正该弹的时候反而不弹。
        MusicActivityOnCreateFingerprint.method.addInstruction(
            2,
            "invoke-static { }, $PROMPT_CLASS->promptIfNeeded()V"
        )
    }
)
