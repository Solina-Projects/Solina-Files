package ir.solina.files

import android.app.Application
import android.os.Build
import coil3.ImageLoader
import coil3.bitmapFactoryMaxParallelism
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.svg.SvgDecoder
import coil3.video.VideoFrameDecoder
import ir.solina.files.core.media.ApkIconFetcher
import ir.solina.files.core.image.VideoThumbnailFetcher
import ir.solina.files.core.media.ApkIconKeyer
import ir.solina.files.core.remote.RemoteCredentialCrypto
import ir.solina.files.core.remote.SafFileSystem
import ir.solina.files.core.root.RootManager
import ir.solina.files.core.shizuku.ShizukuManager
import ir.solina.files.core.dhizuku.DhizukuManager
import ir.solina.files.core.sound.SoundDevice
import ir.solina.files.core.sound.SoundPoolDevice
import ir.solina.files.core.sound.UiSounds
import ir.solina.files.core.util.Formatters
import ir.solina.files.core.vault.Vault
import ir.solina.files.ui.i18n.AppLocales
import ir.solina.files.ui.security.AppLock

class SolinaFilesApp : Application(), SingletonImageLoader.Factory {

    // SoundPool construction and loading 22 samples is deferred until the
    // first enabled sound event instead of running on the application startup path.
    private val soundDevice by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SoundPoolDevice(this).also { it.trackActivities(this) }
    }

    override fun onCreate() {
        super.onCreate()
        AppLocales.install(this)
        AppLocales.applyDefaultIfUnset(this)
        Formatters.locale = resources.configuration.locales[0]
        Vault.init(filesDir, cacheDir)
        RemoteCredentialCrypto.init(this)
        ir.solina.files.feature.explorer.FolderLabels.init(this)
        AppLock.track(this)
        RootManager.init(this)
        SafFileSystem.appContext = this
        runCatching { ShizukuManager.init(this) }
        runCatching { DhizukuManager.init(this) }
        UiSounds.device = object : SoundDevice {
            override val ringer get() = soundDevice.ringer
            override val foreground get() = soundDevice.foreground
            override fun play(sound: ir.solina.files.core.sound.UiSound, loud: Boolean) {
                soundDevice.play(sound, loud)
            }
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .bitmapFactoryMaxParallelism(2)
            .components {
                add(VideoThumbnailFetcher.Factory())
                add(VideoFrameDecoder.Factory())
                if (Build.VERSION.SDK_INT >= 28) add(AnimatedImageDecoder.Factory()) else add(GifDecoder.Factory())
                add(SvgDecoder.Factory())
                add(ApkIconFetcher.Factory())
                add(ApkIconKeyer())
            }
            // Keep file-list thumbnails and rapid image paging free of
            // per-request crossfade animations. Compose already animates
            // selection and row state; image fades add extra work while
            // scrolling through large directories.
            .build()
}
