import groovy.json.JsonOutput
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult

// Include AGP's production, unit-test and instrumentation classpaths, KSP
// processors, and the two configurations that select the raw GenieX AAR.
val genieXArchives = setOf("genieXAndroidAar", "genieXSdkArchive")
val auditReport = providers.gradleProperty("lami.dependencyAuditReport")
    .map { rootProject.file(it) }
    .orElse(layout.buildDirectory.file("reports/dependency-audit/graph.json").map { it.asFile })

fun audited(configuration: Configuration): Boolean =
    configuration.isCanBeResolved && (
        configuration.name.endsWith("CompileClasspath") ||
            configuration.name.endsWith("RuntimeClasspath") ||
            configuration.name.endsWith("KotlinProcessorClasspath") ||
            configuration.name in genieXArchives
        )

fun dependencyDeclarations(configuration: Configuration): List<String> {
    val artifacts = configuration.dependencies.flatMap { dependency ->
        when (dependency) {
            is ExternalModuleDependency -> {
                val version = dependency.versionConstraint.displayName
                val coordinates = listOfNotNull(
                    dependency.group,
                    dependency.name,
                    version.takeIf { it.isNotEmpty() },
                ).joinToString(":")
                val selectors = dependency.artifacts.map { artifact ->
                    "@${artifact.extension}" + (artifact.classifier?.let { ":$it" } ?: "")
                }.sorted().joinToString("")
                listOf("module $coordinates$selectors")
            }
            is ProjectDependency -> listOf("project ${dependency.path}")
            // Local/produced AARs do not appear in Gradle's module resolution graph.
            // Names are portable across checkouts; native/package CI verifies their contents.
            is FileCollectionDependency -> dependency.files.files.map { "file ${it.name}" }
            else -> error("Unsupported dependency in ${configuration.name}: $dependency")
        }
    }
    val constraints = configuration.dependencyConstraints.map { constraint ->
        "constraint ${constraint.group}:${constraint.name}:${constraint.versionConstraint.displayName}"
    }
    return (artifacts + constraints).sorted()
}

val reportDependencyAudit = tasks.register("reportDependencyAudit") {
    group = "verification"
    description = "Reports actual dependency selections and request paths for all enabled classpaths."
    doLast {
        val declarations = sortedMapOf<String, List<String>>()
        val graphs = sortedMapOf<String, Map<String, Any>>()
        for (module in rootProject.subprojects.sortedBy { it.path }) {
            val configurations = module.configurations.filter(::audited).sortedBy { it.name }
            for (configuration in configurations) {
                // AGP copies tested dependencies into resolvable test classpaths.
                // Read declarations from the originating dependency buckets.
                for (owner in configuration.hierarchy.filter {
                    !it.isCanBeResolved || it.name in genieXArchives
                }) {
                    val entries = dependencyDeclarations(owner)
                    if (entries.isNotEmpty()) declarations["${module.path}:${owner.name}"] = entries
                }
                val resolution = configuration.incoming.resolutionResult
                val root = resolution.rootComponent.get().id
                val components = resolution.allComponents
                    .filter { it.id != root }
                    .sortedBy { it.id.displayName }
                    .map { component ->
                        val id = component.id as? ModuleComponentIdentifier
                        mapOf(
                            "id" to component.id.displayName,
                            "module" to id?.let { "${it.group}:${it.module}" },
                            "version" to id?.version,
                            "reasons" to component.selectionReason.descriptions.map {
                                mapOf("cause" to it.cause.name, "description" to it.description)
                            },
                        )
                    }
                val edges = resolution.allDependencies.map { dependency ->
                    val requested = dependency.requested as? ModuleComponentSelector
                    val selected = (dependency as? ResolvedDependencyResult)?.selected?.id
                    val selectedModule = selected as? ModuleComponentIdentifier
                    mapOf(
                        "from" to dependency.from.id.displayName,
                        "requested" to dependency.requested.displayName,
                        "module" to requested?.let { "${it.group}:${it.module}" },
                        "version" to requested?.versionConstraint?.displayName,
                        "constraint" to dependency.isConstraint,
                        "selected" to selected?.displayName,
                        "selectedModule" to selectedModule?.let { "${it.group}:${it.module}" },
                        "selectedVersion" to selectedModule?.version,
                        "failure" to (dependency as? UnresolvedDependencyResult)?.failure?.message,
                    )
                }
                graphs["${module.path}:${configuration.name}"] = mapOf(
                    "root" to root.displayName,
                    "components" to components,
                    "edges" to edges,
                )
            }
        }
        val report = auditReport.get()
        report.parentFile.mkdirs()
        report.writeText(JsonOutput.toJson(mapOf("declarations" to declarations, "classpaths" to graphs)) + "\n")
        logger.lifecycle("Recorded ${graphs.size} dependency graphs in $report")
    }
}

tasks.register<Exec>("verifyDependencyAudit") {
    group = "verification"
    description = "Verifies resolved dependency versions and required declarations against the reviewed inventory."
    dependsOn(reportDependencyAudit)
    commandLine(
        "python3",
        rootProject.file("scripts/verify_dependency_audit.py"),
        "--graph", auditReport.get(),
        "--baseline", rootProject.file("gradle/dependency-audit.json"),
    )
}

// AGP's class-level duplicate detection checks the actual runtime artifacts,
// including file dependencies and Android test APKs, for every enabled variant.
tasks.register("verifyDependencyClasses") {
    group = "verification"
    description = "Runs AGP duplicate-class checks for all application and instrumentation variants."
    dependsOn(rootProject.subprojects.map { module ->
        module.tasks.matching { it.name.startsWith("check") && it.name.endsWith("DuplicateClasses") }
    })
}
