package com.vishnu

import org.jetbrains.dokka.links.DRI
import org.jetbrains.dokka.model.DClass
import org.jetbrains.dokka.model.DInterface
import org.jetbrains.dokka.model.DObject
import org.jetbrains.dokka.model.DisplaySourceSet
import org.jetbrains.dokka.pages.ClasslikePageNode
import org.jetbrains.dokka.pages.ContentDRILink
import org.jetbrains.dokka.pages.ContentGroup
import org.jetbrains.dokka.pages.ContentHeader
import org.jetbrains.dokka.pages.ContentKind
import org.jetbrains.dokka.pages.ContentNode
import org.jetbrains.dokka.pages.ContentStyle
import org.jetbrains.dokka.pages.ContentTable
import org.jetbrains.dokka.pages.ContentText
import org.jetbrains.dokka.pages.DCI
import org.jetbrains.dokka.pages.PageNode
import org.jetbrains.dokka.pages.RootPageNode
import org.jetbrains.dokka.pages.TextStyle
import org.jetbrains.dokka.plugability.DokkaContext
import org.jetbrains.dokka.transformers.pages.PageTransformer

class KnownSubclassesPageTransformer(private val context: DokkaContext) : PageTransformer {

    private data class SubclassInfo(val dri: DRI, val name: String)

    override fun invoke(input: RootPageNode): RootPageNode {
        val inheritorMap = mutableMapOf<DRI, MutableList<SubclassInfo>>()

        // Collect from the Dokka page model (in-module inheritors)
        collectInheritanceInfo(input, inheritorMap)

        // Optionally augment with cross-module data from an external JSON file
        readCrossModuleData(inheritorMap)

        // Compute transitive closure so grandparent pages list all descendants
        computeTransitiveClosure(inheritorMap)

        if (inheritorMap.isEmpty()) return input

        return input.transformContentPagesTree { page ->
            if (page is ClasslikePageNode) {
                val pageDri = page.dri.first()
                val subclasses = inheritorMap[pageDri]
                if (!subclasses.isNullOrEmpty()) {
                    page.modified(
                        content = addKnownSubclassesSection(
                            page.content,
                            pageDri,
                            subclasses.distinctBy { it.dri }.sortedBy { it.name },
                            page.content.sourceSets
                        )
                    )
                } else {
                    page
                }
            } else {
                page
            }
        }
    }

    // ── Collect ──────────────────────────────────────────────────────────

    private fun collectInheritanceInfo(
        node: PageNode,
        map: MutableMap<DRI, MutableList<SubclassInfo>>
    ) {
        if (node is ClasslikePageNode) {
            for (documentable in node.documentables) {
                val supertypes = when (documentable) {
                    is DClass -> documentable.supertypes
                    is DInterface -> documentable.supertypes
                    is DObject -> documentable.supertypes
                    else -> emptyMap()
                }
                for ((_, typeConstructors) in supertypes) {
                    for (tc in typeConstructors) {
                        val parentDri = tc.typeConstructor.dri
                        if (parentDri.isKotlinAnyOrJavaObject()) continue
                        map.getOrPut(parentDri) { mutableListOf() }
                            .add(SubclassInfo(documentable.dri, documentable.name ?: "Unknown"))
                    }
                }
            }
        }
        node.children.forEach { collectInheritanceInfo(it, map) }
    }

    // ── Transitive closure ──────────────────────────────────────────────

    private fun computeTransitiveClosure(map: MutableMap<DRI, MutableList<SubclassInfo>>) {
        // Normalized lookup: match child DRIs (from documentable.dri) to map keys
        // (from typeConstructor.dri) by packageName + classNames, since other DRI
        // fields (target, extra) may differ between the two.
        val keyByName = mutableMapOf<Pair<String?, String?>, DRI>()
        for (key in map.keys) {
            keyByName[key.packageName to key.classNames] = key
        }

        // Fixed-point: keep propagating grandchildren upward until nothing changes.
        // If A→[B,C] and C→[P], then A should also get P.
        var changed = true
        while (changed) {
            changed = false
            for (entry in map.entries) {
                val existing = entry.value.map { it.dri }.toMutableSet()
                for (child in entry.value.toList()) {
                    val childMapKey = keyByName[child.dri.packageName to child.dri.classNames]
                        ?: continue
                    val grandchildren = map[childMapKey] ?: continue
                    for (gc in grandchildren) {
                        if (existing.add(gc.dri)) {
                            entry.value.add(gc)
                            changed = true
                        }
                    }
                }
            }
        }
    }

    // ── Cross-module JSON support ───────────────────────────────────────

    private fun readCrossModuleData(map: MutableMap<DRI, MutableList<SubclassInfo>>) {
        val jsonPath = System.getProperty("dokka.knownSubclasses.dataFile") ?: return
        val file = java.io.File(jsonPath)
        if (!file.exists()) return

        try {
            val content = file.readText().trim()
            if (content.isEmpty() || content == "{}") return
            parseInheritorsJson(content, map)
        } catch (e: Exception) {
            context.logger.warn("Known-subclasses plugin: failed to read $jsonPath – ${e.message}")
        }
    }

    private fun parseInheritorsJson(json: String, map: MutableMap<DRI, MutableList<SubclassInfo>>) {
        val body = json.trimStart('{').trimEnd('}').trim()
        if (body.isEmpty()) return

        var i = 0
        while (i < body.length) {
            val keyStart = body.indexOf('"', i).takeIf { it != -1 } ?: break
            val keyEnd = body.indexOf('"', keyStart + 1).takeIf { it != -1 } ?: break
            val parentFqn = body.substring(keyStart + 1, keyEnd)

            val arrStart = body.indexOf('[', keyEnd).takeIf { it != -1 } ?: break
            val arrEnd = body.indexOf(']', arrStart).takeIf { it != -1 } ?: break
            val arr = body.substring(arrStart + 1, arrEnd)

            val parentDri = fqnToDri(parentFqn)
            var j = 0
            while (j < arr.length) {
                val objStart = arr.indexOf('{', j).takeIf { it != -1 } ?: break
                val objEnd = arr.indexOf('}', objStart).takeIf { it != -1 } ?: break
                val obj = arr.substring(objStart + 1, objEnd)

                val fqn = jsonString(obj, "fqn")
                val name = jsonString(obj, "name")
                if (fqn != null && name != null) {
                    map.getOrPut(parentDri) { mutableListOf() }
                        .add(SubclassInfo(fqnToDri(fqn), name))
                }
                j = objEnd + 1
            }
            i = arrEnd + 1
        }
    }

    // ── Render ──────────────────────────────────────────────────────────

    private fun addKnownSubclassesSection(
        content: ContentNode,
        pageDri: DRI,
        subclasses: List<SubclassInfo>,
        sourceSets: Set<DisplaySourceSet>
    ): ContentNode {
        if (content !is ContentGroup) return content

        val dci = DCI(setOf(pageDri), ContentKind.Comment)

        val header = ContentHeader(
            children = listOf(contentText("Known Subclasses", dci, sourceSets)),
            level = 2, dci = dci, sourceSets = sourceSets, style = emptySet()
        )

        val rows = subclasses.map { sub ->
            ContentGroup(
                children = listOf(
                    ContentDRILink(
                        children = listOf(contentText(sub.name, dci, sourceSets)),
                        address = sub.dri, dci = dci, sourceSets = sourceSets, style = emptySet()
                    )
                ),
                dci = dci, sourceSets = sourceSets, style = setOf(ContentStyle.RowTitle)
            )
        }

        val table = ContentTable(
            header = emptyList(), children = rows,
            dci = dci, sourceSets = sourceSets, style = setOf(ContentStyle.WithExtraAttributes)
        )

        val section = ContentGroup(
            children = listOf(header, table),
            dci = dci, sourceSets = sourceSets, style = setOf(TextStyle.Block)
        )

        return content.copy(children = content.children + section)
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun contentText(text: String, dci: DCI, sourceSets: Set<DisplaySourceSet>) =
        ContentText(text = text, dci = dci, sourceSets = sourceSets, style = emptySet())

    private fun DRI.isKotlinAnyOrJavaObject() =
        (packageName == "kotlin" && classNames == "Any") ||
                (packageName == "java.lang" && classNames == "Object")

    private fun fqnToDri(fqn: String): DRI {
        val dot = fqn.lastIndexOf('.')
        return if (dot == -1) DRI(packageName = "", classNames = fqn)
        else DRI(packageName = fqn.substring(0, dot), classNames = fqn.substring(dot + 1))
    }

    private fun jsonString(obj: String, key: String): String? {
        val tag = "\"$key\""
        val ki = obj.indexOf(tag).takeIf { it != -1 } ?: return null
        val ci = obj.indexOf(':', ki + tag.length).takeIf { it != -1 } ?: return null
        val vs = obj.indexOf('"', ci + 1).takeIf { it != -1 } ?: return null
        val ve = obj.indexOf('"', vs + 1).takeIf { it != -1 } ?: return null
        return obj.substring(vs + 1, ve)
    }
}