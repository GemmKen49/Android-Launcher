package com.avesdrop.suite.feature.workspace

import android.content.Context
import org.json.JSONObject
import java.io.File

internal enum class ProjectKind { Media, Photo }

/**
 * One saved project. [data] is the whole edit as text: a [Project] for video and audio, an [EditRecipe] for a photo.
 * The media files themselves are only referred to, never copied or changed.
 */
internal data class SavedProject(
    val id: String,
    val name: String,
    val kind: ProjectKind,
    val updatedAt: Long,
    val exportedAt: Long,
    val data: String,
) {
    /** True when there are changes that haven't been exported. */
    val isDraft: Boolean get() = exportedAt < updatedAt
}

/** The projects, one small file each in the app's private storage. */
internal class ProjectStore(context: Context) {
    private val filesDir = context.applicationContext.filesDir
    private val folder = File(filesDir, "workspace_projects").apply { mkdirs() }

    private fun file(id: String) = File(folder, "$id.json")

    @Synchronized
    private fun write(project: SavedProject) {
        val json = JSONObject()
            .put("id", project.id).put("name", project.name).put("kind", project.kind.name)
            .put("updated", project.updatedAt).put("exported", project.exportedAt).put("data", project.data)
        // Written beside the real file first, so being killed half-way never damages a project.
        val temp = File(folder, "${project.id}.tmp")
        runCatching {
            temp.writeText(json.toString())
            if (!temp.renameTo(file(project.id))) temp.copyTo(file(project.id), overwrite = true)
        }
        temp.delete()
    }

    private fun read(file: File): SavedProject? = runCatching {
        val o = JSONObject(file.readText())
        SavedProject(
            id = o.getString("id"),
            name = o.getString("name"),
            kind = ProjectKind.valueOf(o.getString("kind")),
            updatedAt = o.getLong("updated"),
            exportedAt = o.optLong("exported"),
            data = o.getString("data"),
        )
    }.getOrNull()

    fun load(id: String): SavedProject? = read(file(id))

    /** All projects, the most recently changed first. */
    fun list(): List<SavedProject> {
        adoptOldPhotoEdit()
        return folder.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull(::read).sortedByDescending { it.updatedAt }
    }

    fun create(name: String, kind: ProjectKind, data: String): SavedProject {
        val now = System.currentTimeMillis()
        var id = now
        while (file(id.toString()).exists()) id++
        return SavedProject(id.toString(), name, kind, now, 0L, data).also(::write)
    }

    /** Saves a change to the edit. Nothing is written when it is the same as before. */
    @Synchronized
    fun save(id: String, data: String) {
        val old = load(id) ?: return
        if (old.data != data) write(old.copy(data = data, updatedAt = System.currentTimeMillis()))
    }

    @Synchronized
    fun markExported(id: String) {
        load(id)?.let { write(it.copy(exportedAt = System.currentTimeMillis())) }
    }

    @Synchronized
    fun rename(id: String, name: String) {
        load(id)?.let { write(it.copy(name = name)) }
    }

    fun duplicate(id: String) {
        val copy = load(id)?.let { create("${it.name} copy", it.kind, it.data) } ?: return
        runCatching { if (stillFile(id).isFile) stillFile(id).copyTo(stillFile(copy.id), overwrite = true) }
    }

    /** The project's thumbnail: the finished picture at its cover moment. */
    fun stillFile(id: String): File = File(File(filesDir, "workspace_stills").apply { mkdirs() }, "$id.jpg")

    fun delete(id: String) {
        file(id).delete()
        stillFile(id).delete()
        removeUnusedFrames()
    }

    /** Where freeze frames are kept: pictures of our own, unlike everything else a project refers to. */
    fun newFrameFile(): File = File(File(filesDir, "workspace_frames").apply { mkdirs() }, "frame_${System.nanoTime()}.jpg")

    /** A new file for the picture of a drawing, kept and removed like the freeze frames. */
    fun newDrawingFile(): File = File(File(filesDir, "workspace_frames").apply { mkdirs() }, "drawing_${System.nanoTime()}.png")

    /** A new file for a reversed clip, kept and removed like the freeze frames. */
    fun newReverseFile(): File = File(File(filesDir, "workspace_frames").apply { mkdirs() }, "reverse_${System.nanoTime()}.mp4")

    private fun removeUnusedFrames() {
        val frames = File(filesDir, "workspace_frames").listFiles().orEmpty()
        if (frames.isEmpty()) return
        val texts = folder.listFiles { f -> f.extension == "json" }.orEmpty().map { runCatching { it.readText() }.getOrNull() }
        // A project that can't be read might use any of them, so then nothing is removed.
        if (texts.any { it == null }) return
        frames.forEach { frame -> if (texts.none { it!!.contains(frame.name) }) frame.delete() }
    }

    /** The one photo edit that was kept before there were projects becomes a project of its own. */
    private fun adoptOldPhotoEdit() {
        val old = File(filesDir, "gallery_editor.json")
        if (!old.isFile) return
        val data = runCatching { old.readText() }.getOrNull()
        val recipe = data?.let { runCatching { decodeRecipe(it) }.getOrNull() }
        if (recipe != null) create(File(recipe.path).nameWithoutExtension, ProjectKind.Photo, data)
        old.delete()
    }
}
