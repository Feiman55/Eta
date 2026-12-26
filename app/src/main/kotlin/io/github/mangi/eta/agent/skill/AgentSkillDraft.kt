package io.github.mangi.eta.agent.skill

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.json.JSONObject

/**
 * [Eta-Fork] 对话固化技能的校验、脱敏与有界落盘。
 *
 * 只在用户明确要求保存技能、由主循环调用 skills_save 时触发：
 * - 无定时器、无后台线程、无常驻服务；
 * - 用户固化技能上限 30 份、单份 4000 字、总目录 512 KiB；
 * - 敏感凭据直接拒绝落盘，8 位以上长数字替换为 <参数>，避免隐私与易变值固化；
 * - 日志最小化：入口 info、拒绝 warn、落定 info，不记录正文。
 */
internal object AgentSkillDraft {
    const val MAX_CHARS = 4_000
    const val MAX_DESCRIPTION_CHARS = 180
    const val MAX_USER_SKILLS = 30
    const val MAX_USER_TOTAL_BYTES = 512 * 1024

    private const val TAG_LOG = "SKILL_DRAFT"
    private val NAME_REGEX = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val REQUIRED_SECTIONS = listOf(
        "入口", "步骤", "容易出错的地方", "怎样算办成", "什么时候停下交给用户",
    )
    private val ALLOWED_SKILL_TOOLS = setOf(
        "skills_list", "skills_read", "skills_read_resource", "skills_list_curated",
        "skills_inspect_github", "skills_install_from_github", "skills_save",
    )
    // 只拒绝「具体凭据」，不拒绝「遇到验证码时停下」这类安全边界描述。
    private val SENSITIVE_PATTERNS = listOf(
        Regex("(?i)(密码|验证码|短信码|passwd|password|api[_-]?key|secret)[ \\t]*[:：=][ \\t]*\\S+"),
        Regex("(?i)(sk|ghp|gho|github_pat)_[A-Za-z0-9_-]{12,}"),
        Regex("(?i)bearer[ \\t]+[A-Za-z0-9._-]{16,}"),
        Regex("\\b\\d{17}[\\dXx]\\b"),
        Regex("\\b\\d{16,19}\\b"),
        Regex("\\b1[3-9]\\d{9}\\b"),
    )
    private val LONG_ID_REGEX = Regex("\\b\\d{8,}\\b")
    private val SKILL_TOOL_REF_REGEX = Regex("`([a-z][a-z0-9_]*)`")

    sealed interface SaveResult {
        data class Success(
            val id: String,
            val name: String,
            val skillFilePath: String,
            val updated: Boolean,
        ) : SaveResult

        data class Rejected(val code: String, val message: String) : SaveResult
    }

    fun save(
        context: Context,
        indexService: SkillIndexService,
        markdown: String,
        updateOf: String?,
        baseHash: String?,
    ): SaveResult {
        val updateTarget = updateOf?.trim().orEmpty()
        AndroidAgentLogger.info(
            "$TAG_LOG start update=${updateTarget.ifBlank { "none" }} chars=${markdown.length}",
        )
        if (markdown.isBlank()) {
            return reject("EMPTY_MARKDOWN", "技能正文为空")
        }
        if (markdown.length > MAX_CHARS) {
            return reject("TOO_LONG", "技能正文超过 $MAX_CHARS 字，请精简后再保存")
        }
        val sensitive = SENSITIVE_PATTERNS.firstOrNull { it.containsMatchIn(markdown) }
        if (sensitive != null) {
            return reject("SENSITIVE_CONTENT", "技能正文含密码、验证码、凭据或证件号，请替换为 <参数> 后再保存")
        }
        val sanitized = LONG_ID_REGEX.replace(markdown, "<参数>").trim()
        val invalidToolRef = SKILL_TOOL_REF_REGEX.findAll(sanitized)
            .map { it.groupValues[1] }
            .firstOrNull { it.startsWith("skills_") && it !in ALLOWED_SKILL_TOOLS }
        if (invalidToolRef != null) {
            return reject("UNKNOWN_SKILL_TOOL", "技能引用了不存在的工具：$invalidToolRef")
        }

        val parsed = parseFrontmatter(sanitized)
        val rawName = parsed["name"].orEmpty().trim()
        val rawDescription = parsed["description"].orEmpty().trim()
        if (!NAME_REGEX.matches(rawName) || rawName.length > 60) {
            return reject("INVALID_NAME", "frontmatter 的 name 需为小写字母、数字与连字符（如 dingtalk-checkin）")
        }
        if (rawDescription.isEmpty()) {
            return reject("MISSING_DESCRIPTION", "frontmatter 缺少 description 触发说明")
        }
        val cleanDescription = rawDescription.replace(Regex("\\s+"), " ").take(MAX_DESCRIPTION_CHARS)
        val normalizedMarkdown = normalizeFrontmatter(sanitized, rawName, cleanDescription)
        val missingSection = REQUIRED_SECTIONS.firstOrNull { section ->
            !Regex("(?m)^#{1,3}\\s*" + Regex.escape(section) + "\\s*$").containsMatchIn(normalizedMarkdown)
        }
        if (missingSection != null) {
            return reject("MISSING_SECTION", "技能正文缺少小节：## $missingSection")
        }

        return try {
            indexService.withMutationLock {
                val root = SkillRuntime.skillsRoot(context)
                val existing = if (updateTarget.isNotBlank()) {
                    indexService.findInstalledSkill(updateTarget)
                } else {
                    null
                }
                if (updateTarget.isNotBlank()) {
                    if (existing == null || !existing.installed) {
                        return@withMutationLock reject("UPDATE_NOT_FOUND", "未找到可更新的用户技能：$updateTarget")
                    }
                    if (existing.source != USER_SKILL_SOURCE) {
                        return@withMutationLock reject("UPDATE_FORBIDDEN", "内置技能不可覆盖")
                    }
                    if (baseHash != null && baseHash.isNotBlank()) {
                        val currentHash = fileHash(File(existing.skillFilePath))
                        if (currentHash != null && !currentHash.startsWith(baseHash.take(12))) {
                            return@withMutationLock reject(
                                "HASH_MISMATCH",
                                "技能已被其它会话更新，请重新读取后再覆盖",
                            )
                        }
                    }
                    val target = File(existing.skillFilePath)
                    atomicWriteSkillFile(target, normalizedMarkdown)
                    indexService.registerInstalledUserSkills(listOf(existing.id))
                    AndroidAgentLogger.info(
                        "$TAG_LOG saved id=${existing.id} updated=true chars=${normalizedMarkdown.length}",
                    )
                    SaveResult.Success(
                        id = existing.id,
                        name = existing.name,
                        skillFilePath = target.absolutePath,
                        updated = true,
                    )
                } else {
                    val targetDir = File(root, rawName)
                    if (File(targetDir, "SKILL.md").exists()) {
                        return@withMutationLock reject(
                            "ALREADY_EXISTS",
                            "同名技能已存在，请传 updateOf 覆盖原技能，避免重复",
                        )
                    }
                    val userEntries = indexService.listSkillsForManagement()
                        .filter { it.source == USER_SKILL_SOURCE && it.installed }
                    if (userEntries.size >= MAX_USER_SKILLS) {
                        return@withMutationLock reject(
                            "QUOTA_EXCEEDED",
                            "用户技能已达 $MAX_USER_SKILLS 份上限，请先删除旧技能或更新已有技能",
                        )
                    }
                    val bytes = normalizedMarkdown.toByteArray(StandardCharsets.UTF_8)
                    val currentBytes = userEntries.sumOf { entry ->
                        runCatching { File(entry.skillFilePath).length() }.getOrDefault(0L)
                    }
                    if (currentBytes + bytes.size > MAX_USER_TOTAL_BYTES) {
                        return@withMutationLock reject(
                            "STORAGE_EXCEEDED",
                            "用户技能总大小已达 ${MAX_USER_TOTAL_BYTES / 1024} KiB 上限，请先清理旧技能",
                        )
                    }
                    val target = File(targetDir, "SKILL.md")
                    atomicWriteSkillFile(target, normalizedMarkdown)
                    indexService.registerInstalledUserSkills(listOf(rawName))
                    AndroidAgentLogger.info(
                        "$TAG_LOG saved id=$rawName updated=false chars=${normalizedMarkdown.length}",
                    )
                    SaveResult.Success(
                        id = rawName,
                        name = rawName,
                        skillFilePath = target.absolutePath,
                        updated = false,
                    )
                }
            }
        } catch (error: Exception) {
            AndroidAgentLogger.error("$TAG_LOG failed", error)
            reject("SAVE_FAILED", "保存技能失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    fun fileHash(file: File): String? = runCatching {
        if (!file.isFile) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        digest.joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun parseFrontmatter(markdown: String): Map<String, String> {
        if (!markdown.startsWith("---")) return emptyMap()
        val end = markdown.indexOf("\n---", startIndex = 3)
        if (end <= 0) return emptyMap()
        return SkillParser.parseSimpleFrontmatter(markdown.substring(3, end).trim('\n', '\r'))
    }

    private fun normalizeFrontmatter(markdown: String, name: String, description: String): String {
        val body = if (markdown.startsWith("---")) {
            val end = markdown.indexOf("\n---", startIndex = 3)
            if (end > 0) markdown.substring(end + 4).trimStart('\n', '\r') else markdown
        } else {
            markdown
        }
        return buildString {
            append("---\n")
            append("name: ").append(name).append('\n')
            append("description: ").append(description.replace('\n', ' ')).append('\n')
            append("---\n\n")
            append(body.trim())
            append('\n')
        }
    }

    private fun atomicWriteSkillFile(target: File, content: String) {
        val dir = target.parentFile ?: error("技能目录不可用")
        if (!dir.exists() && !dir.mkdirs()) error("无法创建技能目录：${dir.name}")
        if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(target.toPath())) {
            error("技能路径不安全")
        }
        val tmp = File(dir, ".SKILL.md.tmp.${System.nanoTime()}")
        try {
            tmp.writeText(content, StandardCharsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching {
                if (Files.exists(tmp.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(tmp.toPath())
            }
        }
    }

    private fun reject(code: String, message: String): SaveResult.Rejected {
        AndroidAgentLogger.warn("$TAG_LOG reject code=$code")
        return SaveResult.Rejected(code, message)
    }

    internal fun toolError(result: SaveResult.Rejected): String = JSONObject()
        .put("ok", false)
        .put("code", result.code)
        .put("message", result.message)
        .toString()

    internal fun toolSuccess(result: SaveResult.Success): String = JSONObject()
        .put("ok", true)
        .put("id", result.id)
        .put("name", result.name)
        .put("skillFilePath", result.skillFilePath)
        .put("updated", result.updated)
        .put("nextTurnRequired", true)
        .toString()
}
