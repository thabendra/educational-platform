package sparta.events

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
 * Writes the Java sources of libs/contracts-events from contracts/asyncapi/events.yaml (CON-01): a record per
 * message, Envelope, EventType, EventTypes and Channels. Fails the build, naming the message and field, when
 * events.yaml has something the generated Java cannot express.
 */
@CacheableTask
abstract class GenerateEvents : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val contract: RegularFileProperty

    @get:Input
    abstract val packageName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val file = contract.get().asFile
        val catalogue = try {
            EventContract.parse(file.readText(Charsets.UTF_8))
        } catch (e: EventContractException) {
            throw GradleException("${file.name} cannot become Java: ${e.message}")
        }
        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        val packageDir = dir.resolve(packageName.get().replace('.', '/'))
        packageDir.mkdirs()
        EventSources.render(packageName.get(), catalogue).forEach { (name, text) ->
            packageDir.resolve(name).writeText(text, Charsets.UTF_8)
        }
    }
}
