package sparta.errors

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Writes the Java enum ErrorCode (PLT-03) and the frontend's errors.ts (CON-03) from contracts/errors/error-catalogue.yaml.
 * Fails the build, naming the code, when an entry has no valid http, grpc, message or retry value.
 */
@CacheableTask
abstract class GenerateErrorCodes : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalogue: RegularFileProperty

    @get:Input
    abstract val packageName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** The frontend's errors.ts (CON-03), written here in the build folder; writeErrorsTs copies it to the frontend. */
    @get:OutputFile
    abstract val typescriptFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val file = catalogue.get().asFile
        val entries = try {
            ErrorCatalogue.parse(file.readText(Charsets.UTF_8))
        } catch (e: CatalogueException) {
            throw GradleException("${file.name} cannot become ErrorCode: ${e.message}")
        }
        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        val target = dir.resolve(packageName.get().replace('.', '/') + "/ErrorCode.java")
        target.parentFile.mkdirs()
        target.writeText(ErrorCatalogue.render(packageName.get(), entries), Charsets.UTF_8)
        val ts = typescriptFile.get().asFile
        ts.parentFile.mkdirs()
        ts.writeText(ErrorCatalogue.renderTypeScript(entries), Charsets.UTF_8)
    }
}

/**
 * The committed frontend file and the generated one (CON-03 AC-4): {@code write} copies the generated errors.ts to the
 * frontend (run it after changing the catalogue, then commit); otherwise it checks, failing when the committed file is
 * missing, stale or edited by hand. The check is part of platform-core's check.
 */
abstract class FrontendErrorsFile : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val generated: RegularFileProperty

    /** frontend/src/base/api/generated/errors.ts: read by the check, written by write. */
    @get:Internal
    abstract val committed: RegularFileProperty

    @get:Input
    abstract val write: Property<Boolean>

    /** Shown in messages: the committed file's path from the repository root. */
    @get:Input
    abstract val committedPath: Property<String>

    init {
        outputs.upToDateWhen { false }   // the committed file can change outside Gradle (a hand edit, a checkout)
    }

    @TaskAction
    fun run() {
        val text = generated.get().asFile.readText(Charsets.UTF_8)
        val target = committed.get().asFile
        if (write.get()) {
            target.parentFile.mkdirs()
            target.writeText(text, Charsets.UTF_8)
            logger.lifecycle("wrote ${committedPath.get()}: commit it")
            return
        }
        val have = if (target.isFile) target.readText(Charsets.UTF_8) else null
        ErrorCatalogue.staleness(text, have, committedPath.get())?.let { throw GradleException(it) }
    }
}
