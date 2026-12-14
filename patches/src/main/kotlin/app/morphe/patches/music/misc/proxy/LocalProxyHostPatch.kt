/*
 * 内置本地代理宿主补丁（B 路线：设置页可配置订阅地址与端口）。
 */

package app.morphe.patches.music.misc.proxy

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.patch
import app.morphe.patches.music.misc.extension.hooks.YouTubeMusicApplicationInitFingerprint
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.playservice.versionCheckPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.shared.misc.settings.preference.InputType
import app.morphe.patches.shared.misc.settings.preference.NonInteractivePreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference.Sorting
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.TextPreference
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.shared.MusicActivityOnCreateFingerprint

private const val PROXY_HOST_CLASS =
    "Lapp/morphe/extension/music/patches/localproxy/MusicProxyBridge;"

private const val PROMPT_CLASS =
    "Lapp/morphe/extension/shared/localproxy/ProxySetupPrompt;"

val localProxyHostPatch = patch(
    name = "Local proxy host",
    description = "Runs a built-in VLESS (WS/TLS) client on 127.0.0.1 and keeps it on the fastest node of " +
            "a subscription. Set the Network proxy patch to 127.0.0.1 with the same port to use it.",
    default = false
) {
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    dependsOn(
        sharedExtensionPatch,
        versionCheckPatch,
        settingsPatch
    )

    execute {
        // 设置 → 更多 → 内置代理：只在这里加，避免和 Network proxy 重复注入同一批偏好。
        PreferenceScreen.MISC.addPreferences(
            PreferenceScreenPreference(
                key = "morphe_local_proxy_screen",
                titleKey = "morphe_local_proxy_screen_title",
                sorting = Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_local_proxy_enabled", summary = true),
                    TextPreference(
                        key = "morphe_local_proxy_sub_url",
                        inputType = InputType.TEXT_MULTI_LINE,
                        tag = "app.morphe.extension.shared.settings.preference.ResettableEditTextPreference"
                    ),
                    TextPreference(
                        key = "morphe_local_proxy_port",
                        inputType = InputType.NUMBER,
                        tag = "app.morphe.extension.shared.settings.preference.ResettableEditTextPreference"
                    ),
                    NonInteractivePreference(
                        key = "morphe_local_proxy_status",
                        selectable = true,
                        tag = "app.morphe.extension.shared.localproxy.LocalProxyStatusPreference"
                    ),
                    NonInteractivePreference(
                        key = "morphe_local_proxy_nodes",
                        selectable = true,
                        tag = "app.morphe.extension.shared.localproxy.LocalProxyNodePreference"
                    ),
                    SwitchPreference("morphe_local_proxy_auto_reselect", summary = true)
                )
            )
        )

        YouTubeMusicApplicationInitFingerprint.method.addInstruction(
            0,
            "invoke-static { }, $PROXY_HOST_CLASS->start()V"
        )

        // Activity 里再补一次 start()（幂等），随后挂上首次启动的订阅引导弹框。
        // 顺序很关键：start() 必须在 promptIfNeeded() 前面注册指令，否则 Activity 刚创建时
        // 弹窗里的「保存」调用 refreshNow() 时 start() 还没跑过。
        MusicActivityOnCreateFingerprint.method.apply {
            addInstruction(0, "invoke-static { }, $PROXY_HOST_CLASS->start()V")
            addInstruction(1, "invoke-static { }, $PROMPT_CLASS->promptIfNeeded()V")
        }
    }
}
