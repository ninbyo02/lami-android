package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.AgentSkillParser
import io.github.ninbyo02.lami.skills.web.WebSearchSkill
import java.io.File

internal fun testWebSearchSkill(): WebSearchSkill = WebSearchSkill(AgentSkillParser.parse(
    File("../skills/web-search/SKILL.md").readText(),
))
