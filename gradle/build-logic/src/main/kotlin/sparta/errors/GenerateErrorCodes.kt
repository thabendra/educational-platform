package sparta.errors

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Writes the Java enum ErrorCode from contracts/errors/error-catalogue.yaml (PLT-03). Fails the build,
 * naming the code, when an entry has no valid http, grpc, message or retry value.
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
    }
}
