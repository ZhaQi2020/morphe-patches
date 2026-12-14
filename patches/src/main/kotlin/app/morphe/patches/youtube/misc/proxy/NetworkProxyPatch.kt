/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/1823
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.misc.proxy

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patches.shared.misc.proxy.EXTENSION_CLASS
import app.morphe.patches.shared.misc.proxy.baseNetworkProxyPatch
import app.morphe.patches.youtube.misc.extension.hooks.YouTubeApplicationInitFingerprint
import app.morphe.patches.youtube.misc.extension.sharedExtensionPatch
import app.morphe.patches.youtube.misc.playservice.is_20_47_or_greater
import app.morphe.patches.youtube.misc.playservice.is_21_12_or_greater
import app.morphe.patches.youtube.misc.playservice.versionCheckPatch
import app.morphe.patches.youtube.misc.settings.PreferenceScreen
import app.morphe.patches.youtube.misc.settings.settingsPatch
import app.morphe.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.patches.youtube.shared.YouTubeActivityOnCreateFingerprint

private const val LOCAL_PROXY_BRIDGE_CLASS =
    "Lapp/morphe/extension/youtube/patches/localproxy/YouTubeProxyBridge;"

private const val PROMPT_CLASS =
    "Lapp/morphe/extension/shared/localproxy/ProxySetupPrompt;"

val networkProxyPatch = baseNetworkProxyPatch(
    preferenceScreen = PreferenceScreen.MISC,
    targetUsesProxyListInt = {
        is_21_12_or_greater
    },
    patchNotCompatibleMessage = {
        if (is_20_47_or_greater) {
            null
        } else {
            "Network proxy requires YouTube 20.47.62 or newer."
        }
    },
    block = {
        dependsOn(
            sharedExtensionPatch,
            settingsPatch,
            versionCheckPatch
        )

        compatibleWith(COMPATIBILITY_YOUTUBE)
    },
    executeBlock = {
        arrayOf(
            YouTubeApplicationInitFingerprint,
            YouTubeActivityOnCreateFingerprint
        ).forEach { fingerprint ->
            fingerprint.method.addInstruction(
                0,
                "invoke-static { }, $EXTENSION_CLASS->initialize()V"
            )
            // Network proxy 一开就同时拉起内置代理，避免漏勾 Local proxy host 后端口无人监听。
            // start() 自身幂等，与 Local proxy host 同时启用也只会启动一次。
            fingerprint.method.addInstruction(
                1,
                "invoke-static { }, $LOCAL_PROXY_BRIDGE_CLASS->start()V"
            )
        }

        // 订阅引导只挂在 Activity onCreate：Application init 阶段还没有 Activity，
        // 挂在那里会白白耗尽重试次数，导致真正该弹的时候反而不弹。
        YouTubeActivityOnCreateFingerprint.method.addInstruction(
            2,
            "invoke-static { }, $PROMPT_CLASS->promptIfNeeded()V"
        )
    }
)
