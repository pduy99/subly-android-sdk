package com.helios.subly.translator.litertlm

import android.content.Context
import com.helios.subly.core.downloader.ModelDownloader
import com.helios.subly.core.model.DelegateType
import com.helios.subly.core.model.LanguageConfig
import com.helios.subly.core.model.ModelPrepState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File

/** A translator over [factory] with its model already on disk under [dir]. */
internal fun fakeTranslator(dir: File, factory: LlmEngineFactory): LiteRtLmTranslator {
    val context: Context = mock {
        on { filesDir } doReturn dir
        on { cacheDir } doReturn dir
    }
    val loader = object : LiteRtLmModelLoader(context, NoDownloads) {
        override fun modelFile(model: LiteRtLmModel) = File(dir, model.fileName)
        override fun isReady(model: LiteRtLmModel) = true
        override fun insufficientSpace(model: LiteRtLmModel): String? = null
        override fun provisionWithProgress(model: LiteRtLmModel): Flow<Float> = flowOf(1f)
    }
    return LiteRtLmTranslator(
        context = context,
        model = LiteRtLmModel.GEMMA4_E2B_IT,
        loader = loader,
        threadCount = 1,
        preferredDelegates = listOf(DelegateType.CPU),
        engineFactory = factory,
    )
}

internal val EN_VI = LanguageConfig(source = "en", target = "vi")

internal suspend fun LiteRtLmTranslator.prepared(): LiteRtLmTranslator = apply {
    val state = prepareModel(EN_VI).first { it is ModelPrepState.Ready || it is ModelPrepState.Error }
    assertTrue("prepare failed: $state", state is ModelPrepState.Ready)
}

private object NoDownloads : ModelDownloader {
    override fun downloadModel(url: String, destFile: File): Flow<Float> = emptyFlow()
}
