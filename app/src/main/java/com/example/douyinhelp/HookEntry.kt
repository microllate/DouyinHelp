package com.example.douyinhelp

import android.app.Application
import android.view.MotionEvent
import com.highcapable.yukihookapi.annotation.xposed.InjectYukiHookWithXposed
import com.highcapable.yukihookapi.hook.factory.configs
import com.highcapable.yukihookapi.hook.factory.encase
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.log.loggerD
import com.highcapable.yukihookapi.hook.xposed.proxy.IYukiHookXposedInit
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.base.StringMatcher
import java.lang.reflect.Constructor
import java.lang.reflect.Field

@InjectYukiHookWithXposed
class HookEntry : IYukiHookXposedInit {

    override fun onInit() = configs { isDebug = false }

    override fun onHook() = encase {
        loadApp(name = "com.ss.android.ugc.aweme") {
            if (processName != "com.ss.android.ugc.aweme") return@loadApp

            val classLoader = appClassLoader ?: return@loadApp
            val baseClass = Class.forName(
                "com.ss.android.ugc.aweme.feed.panel.BaseListFragmentPanel", false, classLoader
            )
            val awemeClass = Class.forName(
                "com.ss.android.ugc.aweme.feed.model.Aweme", false, classLoader
            )
            val methods = baseClass.declaredMethods
            val handleDoubleClick = methods.singleOrNull {
                it.name == "handleDoubleClick" &&
                    it.parameterTypes.singleOrNull() == MotionEvent::class.java
            } ?: return@loadApp
            val getCurrentAwemeMethod = methods.singleOrNull {
                it.name == "getCurrentAweme" && it.parameterTypes.isEmpty()
            }?.apply { isAccessible = true } ?: return@loadApp

            fun findVideoCallback(name: String, parameterCount: Int = 1) = methods.singleOrNull {
                it.name == name && it.parameterTypes.size == parameterCount &&
                    it.returnType == Void.TYPE
            }?.apply { isAccessible = true }

            val handleVideoEventMethod = findVideoCallback("handleVideoEvent") ?: return@loadApp
            // The callback exposes the event type even when its class name is obfuscated.
            val eventType = handleVideoEventMethod.parameterTypes.single()
            val videoEventConstructor = findVideoEventConstructor(eventType, awemeClass)
                ?: findVideoEventClass(appInfo.sourceDir, classLoader)
                    ?.takeIf { eventType.isAssignableFrom(it) }
                    ?.let { findVideoEventConstructor(it, awemeClass) }
                ?: return@loadApp

            findClass(baseClass.name).hook {
                injectMember {
                    method {
                        name = handleDoubleClick.name
                        param(*handleDoubleClick.parameterTypes.map { it.name }.toTypedArray())
                    }
                    beforeHook {
                        try {
                            val aweme = getCurrentAwemeMethod.invoke(instance) ?: return@beforeHook
                            DownloadHelper.updateCurrentAweme(aweme)
                            registerDownloadListener()

                            val openCommentEvent = videoEventConstructor.newInstance(7, aweme)
                            handleVideoEventMethod.invoke(instance, openCommentEvent)
                            resultNull()
                        } catch (e: Throwable) {
                            loggerD(msg = "Double click action failed: ${e.stackTraceToString()}")
                        }
                    }
                }
            }

            val onVideoPlayerEvent = findVideoCallback("onVideoPlayerEvent")
            val pauseMethod = findVideoCallback("pauseCurrentPlayerWithListener", 0)
            val showPauseMethod = findVideoCallback("showIvWhenPause", 0)

            if (onVideoPlayerEvent != null && pauseMethod != null) {
                var cachedCodeField: Field? = null

                findClass(baseClass.name).hook {
                    injectMember {
                        method {
                            name = onVideoPlayerEvent.name
                            param(*onVideoPlayerEvent.parameterTypes.map { it.name }.toTypedArray())
                        }
                        afterHook {
                            try {
                                val aweme = getCurrentAwemeMethod.invoke(instance)
                                DownloadHelper.updateCurrentAweme(aweme)
                                registerDownloadListener()

                                val event = args[0] ?: return@afterHook
                                val codeField = cachedCodeField ?: event.javaClass.declaredFields.firstOrNull {
                                    it.type == Int::class.javaPrimitiveType
                                }?.apply {
                                    isAccessible = true
                                    cachedCodeField = this
                                } ?: return@afterHook

                                if (codeField.getInt(event) != 7) return@afterHook

                                pauseMethod.invoke(instance)
                                showPauseMethod?.invoke(instance)
                            } catch (e: Throwable) {
                                loggerD(msg = "Video event handling failed: ${e.stackTraceToString()}")
                            }
                        }
                    }
                }
            }

            loggerD(msg = "DouyinHelp hooks initialized successfully")
        }
    }

    private fun findVideoEventConstructor(eventClass: Class<*>, awemeClass: Class<*>): Constructor<*>? =
        eventClass.declaredConstructors.firstOrNull { constructor ->
            val types = constructor.parameterTypes
            types.size == 2 &&
                (types[0] == Int::class.javaPrimitiveType || types[0] == Int::class.javaObjectType) &&
                types[1].isAssignableFrom(awemeClass)
        }?.apply { isAccessible = true }

    private fun findVideoEventClass(apkPath: String, classLoader: ClassLoader): Class<*>? {
        return runCatching {
            System.loadLibrary("dexkit")
            DexKitBridge.create(apkPath).use { bridge ->
                val eventData = bridge.findClass {
                    matcher {
                        usingStrings {
                            add(StringMatcher("VideoEvent", StringMatchType.Contains))
                            add(StringMatcher("param", StringMatchType.Contains))
                            add(StringMatcher("videoType", StringMatchType.Contains))
                            add(StringMatcher("isPlaying", StringMatchType.Contains))
                        }
                        methods { add { name = "toString" } }
                    }
                }.singleOrNull() ?: return null
                Class.forName(eventData.name, false, classLoader)
            }
        }.onFailure {
            loggerD(msg = "VideoEvent lookup failed: ${it.stackTraceToString()}")
        }.getOrNull()
    }

    private fun registerDownloadListener() {
        val application = getCurrentApplication() ?: return
        DownloadHelper.registerClipboardListener(application)
    }

    private fun getCurrentApplication(): Application? {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val method = activityThread.getDeclaredMethod("currentApplication")
            method.isAccessible = true
            method.invoke(null) as? Application
        } catch (e: Throwable) {
            loggerD(msg = "Get current application failed: ${e.stackTraceToString()}")
            null
        }
    }
}
