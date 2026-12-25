package com.avesdrop.suite

import android.app.Application
import com.avesdrop.suite.core.registry.AppRegistry
import com.avesdrop.suite.core.search.AppsProvider
import com.avesdrop.suite.core.search.PlaceholderSearchProvider
import com.avesdrop.suite.core.search.SearchCategory
import com.avesdrop.suite.core.search.SearchRegistry
import com.avesdrop.suite.core.search.ShortcutsProvider
import com.avesdrop.suite.feature.files.FilesApp
import com.avesdrop.suite.feature.files.FilesSearchProvider
import com.avesdrop.suite.feature.gallery.GalleryApp
import com.avesdrop.suite.feature.gallery.GallerySearchProvider
import com.avesdrop.suite.feature.documents.DocumentsApp
import com.avesdrop.suite.feature.music.MusicApp
import com.avesdrop.suite.feature.player.PlayerApp
import com.avesdrop.suite.feature.terminal.TerminalApp
import com.avesdrop.suite.feature.workspace.WorkspaceApp

class SuiteApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppRegistry.register(listOf(FilesApp, GalleryApp, MusicApp, PlayerApp, DocumentsApp, TerminalApp, WorkspaceApp))

        SearchRegistry.register(AppsProvider(this))
        SearchRegistry.register(ShortcutsProvider(this))
        SearchRegistry.register(FilesSearchProvider(this))
        SearchRegistry.register(GallerySearchProvider(this))
        // Replace each placeholder with the feature's real provider when that feature is built.
        listOf(
            SearchCategory.Videos,
            SearchCategory.Music,
            SearchCategory.Documents,
        ).forEach { SearchRegistry.register(PlaceholderSearchProvider(it)) }
    }
}
