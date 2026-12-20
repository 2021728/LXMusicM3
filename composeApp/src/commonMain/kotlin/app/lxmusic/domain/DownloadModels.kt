package app.lxmusic.domain

import kotlinx.serialization.Serializable

/** 声明档位与文件实际格式/码率不一致时的三选一策略（D7）。 */
enum class TagMismatchPolicy { FALLBACK_NEXT, KEEP_WITH_WARNING, ABORT }

enum class DownloadStatus {
    QUEUED, RESOLVING, DOWNLOADING, VALIDATING, TAGGING, VERIFYING,
    SUCCESS, FALLBACK_USED, TAG_VERIFY_FAILED, METADATA_FAILED, AUDIO_FAILED, RATE_LIMITED, CANCELLED, ALL_EXHAUSTED;

    val isTerminal: Boolean
        get() = this !in setOf(QUEUED, RESOLVING, DOWNLOADING, VALIDATING, TAGGING, VERIFYING)
}

@Serializable
data class AttemptRecord(
    val sourceKey: String,
    val scriptId: String? = null,
    val quality: String? = null,
    val stage: String,
    val ok: Boolean,
    val reason: String,
    val httpStatus: Int? = null,
    val contentType: String? = null,
    val host: String? = null,
)

/** 下载引擎的最终结果；metadataWarning 与音频失败分开表达（元数据提示不影响音频下载结论）。 */
@Serializable
data class DownloadResult(
    val file: String? = null,
    val retainedTempPath: String? = null,
    val quality: String? = null,
    val sourceKey: String? = null,
    val scriptId: String? = null,
    val status: DownloadStatus,
    val warning: String? = null,
    val metadataWarning: String? = null,
    val attempts: List<AttemptRecord> = emptyList(),
    val verifyReport: String? = null,
    /** 网络中断/取消后保留断点数据，可「继续下载」通过 HTTP Range 续传。 */
    val resumable: Boolean = false,
) {
    val filePath: String? get() = file
}

/** 断点续传持久化的来源档位（LxQuality 以 lxKey 字符串保存）。 */
@Serializable
data class ResumeSource(
    val scriptId: String,
    val sourceKey: String,
    val name: String,
    val qualities: List<String>,
)

/** 任务中断时保存的续传上下文：重新取址后对残留 .part 发起 HTTP Range 续传。 */
@Serializable
data class ResumeState(
    val song: Song,
    val preferredOrder: List<String>,
    val sources: List<ResumeSource>,
)

/** 一个可参与下载的音源实例（来源于某个脚本中声明的 key，带当前有效档位）。 */
data class SourceChoice(
    val scriptId: String,
    val sourceKey: String,
    val name: String,
    val effectiveQualities: Set<LxQuality>,
)

enum class DownloadStage(val label: String) {
    RESOLVE("取址"), DOWNLOAD("下载"), VALIDATE("校验"), TAG("写标签"), VERIFY("核验"), DONE("完成"),
}

data class DownloadProgress(
    val stage: DownloadStage,
    val quality: LxQuality? = null,
    val sourceKey: String? = null,
    val bytesWritten: Long = 0L,
    val totalBytes: Long? = null,
    val message: String? = null,
)
