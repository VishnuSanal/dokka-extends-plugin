package com.vishnu

import org.jetbrains.dokka.CoreExtensions
import org.jetbrains.dokka.plugability.DokkaPlugin
import org.jetbrains.dokka.plugability.DokkaPluginApiPreview
import org.jetbrains.dokka.plugability.PluginApiPreviewAcknowledgement

/**
 * A Dokka plugin that adds a "Known Subclasses" section to every class/interface page
 * listing all types that extend or implement it — including transitive inheritors.
 *
 * Works within a single module out of the box. For cross-module support in multi-module
 * Dokka builds, set the system property `dokka.knownSubclasses.dataFile` to a JSON file
 * containing pre-collected inheritance data in the format:
 * ```json
 * {
 *   "com.example.ParentClass": [
 *     {"fqn": "com.example.ChildA", "name": "ChildA"},
 *     {"fqn": "com.other.ChildB", "name": "ChildB"}
 *   ]
 * }
 * ```
 */
class KnownSubclassesPlugin : DokkaPlugin() {

    val knownSubclassesTransformer by extending {
        CoreExtensions.pageTransformer providing ::KnownSubclassesPageTransformer
    }

    @OptIn(DokkaPluginApiPreview::class)
    override fun pluginApiPreviewAcknowledgement() = PluginApiPreviewAcknowledgement
}
