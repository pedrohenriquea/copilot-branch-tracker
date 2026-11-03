package com.pedrohenriquea.copilottracker

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import git4idea.GitUtil
import git4idea.repo.GitRepository
import java.util.concurrent.ConcurrentHashMap

data class BranchContext(val repo: String, val branch: String)

/** Branch usada para projetos que não são repositório Git. */
const val NO_GIT_BRANCH = "(sem git)"

/** Projeto e branch de cada projeto aberto, pela API Git da IDE (git4idea). */
object GitInfo {
    /** Último repositório com arquivo aberto em cada projeto. */
    private val last = ConcurrentHashMap<Project, GitRepository>()

    /**
     * Projeto e branch pelo arquivo aberto no editor: o repositório Git que o
     * contém. Sem arquivo aberto (ex.: só chat ou terminal), mantém o último;
     * sem Git, o nome do projeto com a branch "(sem git)".
     */
    fun current(project: Project): BranchContext? {
        if (project.isDisposed) return null
        return ReadAction.compute<BranchContext?, RuntimeException> {
            if (project.isDisposed) return@compute null
            val manager = GitUtil.getRepositoryManager(project)
            val repos = manager.repositories
            val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
            val found = file?.let { manager.getRepositoryForFileQuick(it) }
            if (found != null) last[project] = found
            val repo = last[project]?.takeIf { it in repos && !it.isDisposed } ?: repos.firstOrNull()
            if (repo == null) BranchContext(project.name, NO_GIT_BRANCH) else repoContext(repo)
        }
    }

    fun forget(project: Project) {
        last.remove(project)
    }

    private fun repoContext(repo: GitRepository): BranchContext {
        val branch = repo.currentBranchName
            ?: repo.currentRevision?.let { "detached@${it.take(7)}" }
            ?: "(sem branch)"
        return BranchContext(repoName(repo), branch)
    }

    /** "org/repo" a partir do remote origin; senão, o nome da pasta. */
    private fun repoName(repo: GitRepository): String {
        val remote = repo.remotes.firstOrNull { it.name == "origin" } ?: repo.remotes.firstOrNull()
        val url = remote?.firstUrl ?: remote?.pushUrls?.firstOrNull()
        val m = url?.let { Regex("[:/]([^/:]+/[^/]+?)(?:\\.git)?/?$").find(it) }
        return m?.groupValues?.get(1) ?: repo.root.name
    }
}
