package io.github.mangi.eta.data.repository.backup

import android.content.Context
import io.github.mangi.eta.agent.skill.SkillArchiveInspectionResult
import io.github.mangi.eta.agent.skill.SkillInstallResult
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.USER_SKILL_SOURCE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
internal data class UserSkillBackupManifestEntry(
    val id: String,
    val enabled: Boolean,
)

@Serializable
internal data class UserSkillBackupManifest(
    val format: String = "eta-user-skills",
    val schemaVersion: Int = 1,
    val exportedAt: Long = 0L,
    val skills: List<UserSkillBackupManifestEntry> = emptyList(),
)

internal class UserSkillBackupException(val reason: Reason) : IllegalArgumentException(reason.name) {
    enum class Reason { EMPTY, TOO_LARGE, INVALID_ARCHIVE, CONFLICT, FAILED }
}

internal data class UserSkillBackupInspection(
    val skills: List<Candidate>,
    val disabledIds: Set<String>,
) {
    data class Candidate(
        val id: String,
        val name: String,
        val relativePath: String,
    )
}

/** 独立的用户 Skill ZIP 备份；不触碰主备份格式与内置技能。 */
internal object UserSkillBackupRepository {
    private const val MANIFEST_NAME = "manifest.json"
    private const val SKILL_FILE_NAME = "SKILL.md"
    private const val FORMAT = "eta-user-skills"
    private const val SCHEMA_VERSION = 1
    private const val MAX_EXTRACTED_BYTES = 128L * 1024L * 1024L
    private const val MAX_ENTRIES = 2048
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun export(context: Context, output: OutputStream): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val skillsRoot = SkillRuntime.skillsRoot(appContext).canonicalFile.toPath()
        val skills = SkillRuntime.createIndexService(appContext)
            .listSkillsForManagement(forceRefresh = true)
            .filter { it.source == USER_SKILL_SOURCE && it.installed }
            .sortedBy { it.id }
        if (skills.isEmpty()) throw UserSkillBackupException(UserSkillBackupException.Reason.EMPTY)

        val payloads = mutableListOf<Pair<String, File>>()
        var extractedBytes = 0L
        for (skill in skills) {
            val root = File(skill.rootPath).canonicalFile
            if (!root.toPath().startsWith(skillsRoot)) continue
            val skillFile = File(root, SKILL_FILE_NAME)
            if (!skillFile.isFile || Files.isSymbolicLink(skillFile.toPath())) continue
            val files = root.walkTopDown()
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile }
                .toList()
            for (file in files) {
                val relative = file.toPath().relativeTo(root.toPath())
                    .toString().replace(File.separatorChar, '/')
                extractedBytes += file.length()
                if (extractedBytes > MAX_EXTRACTED_BYTES ||
                    payloads.size >= MAX_ENTRIES - skills.size - 1
                ) {
                    throw UserSkillBackupException(UserSkillBackupException.Reason.TOO_LARGE)
                }
                payloads += "${skill.id}/$relative" to file
            }
        }
        if (payloads.isEmpty()) throw UserSkillBackupException(UserSkillBackupException.Reason.EMPTY)

        val manifest = UserSkillBackupManifest(
            format = FORMAT,
            schemaVersion = SCHEMA_VERSION,
            exportedAt = System.currentTimeMillis(),
            skills = skills.map { UserSkillBackupManifestEntry(id = it.id, enabled = it.enabled) },
        )
        val manifestBytes = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        if (payloads.size + 1 > MAX_ENTRIES) {
            throw UserSkillBackupException(UserSkillBackupException.Reason.TOO_LARGE)
        }
        ZipOutputStream(output.buffered()).use { zip ->
            payloads.forEach { (entryName, file) ->
                zip.putNextEntry(ZipEntry(entryName))
                file.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry(MANIFEST_NAME))
            zip.write(manifestBytes)
            zip.closeEntry()
        }
        skills.size
    }

    suspend fun inspect(
        context: Context,
        openStream: () -> InputStream,
    ): UserSkillBackupInspection = withContext(Dispatchers.IO) {
        val installer = SkillRuntime.createPackageInstaller(context.applicationContext)
        when (val result = installer.inspectRepositoryZip(openStream)) {
            is SkillArchiveInspectionResult.Failure ->
                throw UserSkillBackupException(UserSkillBackupException.Reason.INVALID_ARCHIVE)
            is SkillArchiveInspectionResult.Success -> {
                if (result.candidates.isEmpty()) {
                    throw UserSkillBackupException(UserSkillBackupException.Reason.INVALID_ARCHIVE)
                }
                val manifest = readManifest(openStream)
                UserSkillBackupInspection(
                    skills = result.candidates.map {
                        UserSkillBackupInspection.Candidate(it.id, it.name, it.relativePath)
                    },
                    disabledIds = manifest?.skills
                        ?.filter { !it.enabled }
                        ?.mapTo(mutableSetOf()) { it.id }
                        ?: emptySet(),
                )
            }
        }
    }

    suspend fun importSkills(
        context: Context,
        openStream: () -> InputStream,
        inspection: UserSkillBackupInspection,
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val installer = SkillRuntime.createPackageInstaller(appContext)
        val result = installer.installRepositoryZip(
            openStream = openStream,
            selectedPaths = inspection.skills.map { it.relativePath },
            replaceUserSkills = true,
            expectedReplacementIds = inspection.skills.mapTo(mutableSetOf()) { it.id },
        )
        when (result) {
            is SkillInstallResult.Success -> {
                val index = SkillRuntime.createIndexService(appContext)
                inspection.disabledIds.forEach { id ->
                    runCatching { index.setSkillEnabled(id, false) }
                }
                result.installed.size
            }
            is SkillInstallResult.Conflict ->
                throw UserSkillBackupException(UserSkillBackupException.Reason.CONFLICT)
            is SkillInstallResult.Failure ->
                throw UserSkillBackupException(UserSkillBackupException.Reason.FAILED)
        }
    }

    private fun readManifest(openStream: () -> InputStream): UserSkillBackupManifest? = runCatching {
        var found: UserSkillBackupManifest? = null
        openStream().use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (found == null) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == MANIFEST_NAME) {
                        found = json.decodeFromString<UserSkillBackupManifest>(
                            zip.readBytes().toString(Charsets.UTF_8),
                        )
                    }
                }
            }
        }
        found
    }.getOrNull()
}
