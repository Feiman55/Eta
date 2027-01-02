package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

internal object AgentSkillToolCatalog {
    fun appendTo(
        tools: JSONArray,
        githubDiscovery: Boolean = false,
        githubInstall: Boolean = false,
    ) {
        tools
            .put(
                AgentToolSchema.function(
                    name = "skills_list",
                    description = "List installed skills with their IDs, names, descriptions, and capabilities.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "query",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Optional keyword filter across ID, name, and description."),
                                )
                                .put(
                                    "limit",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Max skills to return (1-200, default 50)."),
                                ),
                        ),
                ),
            )
            .put(
                AgentToolSchema.function(
                    name = "skills_read",
                    description = "Read the full SKILL.md body of an installed skill by ID, name, or path when the task matches that skill.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "skillId",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Skill ID, name, or SKILL.md path (call skills_list first if unsure)."),
                                )
                                .put(
                                    "maxChars",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Max characters to return (512-64000, default 16000)."),
                                ),
                        )
                        .put("required", JSONArray().put("skillId")),
                ),
            )
            .put(
                AgentToolSchema.function(
                    name = "skills_read_resource",
                    description = "Read a bounded UTF-8 text resource inside an enabled skill directory (e.g. references/guide.md) without executing scripts or escaping the skill root.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "skillId",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 500)
                                        .put("description", "Installed skill ID, name, or SKILL.md path."),
                                )
                                .put(
                                    "relativePath",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 1_000)
                                        .put("description", "Safe path relative to the skill root, e.g. references/guide.md."),
                                )
                                .put(
                                    "maxChars",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 512)
                                        .put("maximum", 64_000)
                                        .put("description", "Max characters to return (default 16000)."),
                                ),
                        )
                        .put(
                            "required",
                            JSONArray().put("skillId").put("relativePath"),
                        ),
                ),
            )
        if (githubDiscovery) appendGitHubDiscoveryTools(tools)
        if (githubInstall) appendGitHubInstallTool(tools)
    }

    private fun appendGitHubDiscoveryTools(tools: JSONArray) {
        tools
            .put(
                AgentToolSchema.function(
                    name = "skills_list_curated",
                    description = "Read-only list of installable skills in the public curated catalog (openai/skills). Pass the returned commitSha as ref when installing.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject()),
                ),
            )
            .put(
                AgentToolSchema.function(
                    name = "skills_inspect_github",
                    description = "Read-only inspect a public GitHub repo and list directories containing SKILL.md without installing. Pin installs with the returned commitSha; ask the user if multiple candidates exist.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "repository",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 500)
                                        .put("description", "Public owner/repo or https://github.com/... URL."),
                                )
                                .put(
                                    "ref",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 200)
                                        .put("description", "Optional branch, tag, or commit hash (defaults to default branch)."),
                                )
                                .put(
                                    "path",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 1_000)
                                        .put("description", "Optional relative directory inside the repo to narrow the search."),
                                ),
                        )
                        .put("required", JSONArray().put("repository")),
                ),
            )
    }

    private fun appendGitHubInstallTool(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "skills_install_from_github",
                description = "Install selected skill directories from a public GitHub repo (paths must come from skills_inspect_github). On a single replaceable user-skill SKILL_CONFLICT, retry with replaceExisting=true using the exact repository, commitSha, path, and id; built-in skills cannot be overwritten. Does not execute scripts; new skills take effect on the next turn.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "repository",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 500)
                                    .put("description", "Public owner/repo or https://github.com/... URL."),
                            )
                            .put(
                                "ref",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 200)
                                    .put("description", "Optional branch, tag, or commit hash (prefer commitSha from inspect)."),
                            )
                            .put(
                                "paths",
                                JSONObject()
                                    .put("type", "array")
                                    .put("description", "Exact relative skill directory paths returned by inspect.")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "string")
                                            .put("maxLength", 1_000),
                                    )
                                    .put("minItems", 1)
                                    .put("maxItems", 20)
                                    .put("uniqueItems", true),
                            )
                            .put(
                                "replaceExisting",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "Set true only when replaying a single replaceable SKILL_CONFLICT (one path and the returned commitSha)."),
                            )
                            .put(
                                "expectedReplacementId",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 500)
                                    .put("description", "Required when replaceExisting=true: copy the exact id from SKILL_CONFLICT; never guess."),
                            ),
                    )
                    .put("required", JSONArray().put("repository").put("paths")),
            ),
            )
            .put(
                AgentToolSchema.function(
                    name = "skills_save",
                    description = "把本轮已办成的流程固化为用户 Skill（写入 files/skills/<id>/SKILL.md，下一轮起生效）。仅当用户明确要求保存/固化/记住这套做法时调用，并先给出预览获用户确认。markdown 需含 frontmatter(name/description) 与五小节：## 入口、## 步骤、## 容易出错的地方、## 怎样算办成、## 什么时候停下交给用户；步骤写定位线索与预期变化，不写固定坐标、不写凭据，易变值用 <参数> 占位。更新已有用户技能时传 updateOf，可选 baseHash 防止并发覆盖。",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "markdown",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 4000)
                                        .put("description", "完整的 SKILL.md 文本，含 frontmatter 与五个必需小节。"),
                                )
                                .put(
                                    "updateOf",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 500)
                                        .put("description", "可选，要覆盖的已有用户技能 id；不传则新建。"),
                                )
                                .put(
                                    "baseHash",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 64)
                                        .put("description", "可选，updateOf 对应原 SKILL.md 的 SHA-256 前 12 位。"),
                                ),
                        )
                        .put("required", JSONArray().put("markdown")),
                ),
            )
    }
}
