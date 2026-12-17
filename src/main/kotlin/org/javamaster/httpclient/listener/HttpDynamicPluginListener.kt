package org.javamaster.httpclient.listener

import com.intellij.ide.impl.ProjectUtil
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.util.application
import org.javamaster.httpclient.utils.FileTopUtils.clearFileStatus
import org.javamaster.httpclient.utils.FileTopUtils.dispose
import org.javamaster.httpclient.utils.FileTopUtils.initFileStatus
import org.javamaster.httpclient.utils.PluginUtils.invokeAndWaitIfNeeded

/**
 * @author yudong
 */
class HttpDynamicPluginListener : DynamicPluginListener {

    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        // 只处理本插件自己的卸载, 并且要等旧 ClassLoader 的 UI 清理完成后再让平台卸载
        if (!isOwnPlugin(pluginDescriptor)) return

        dispose()

        invokeAndWaitIfNeeded {
            for (project in ProjectUtil.getOpenProjects()) {
                val fileEditorManager = FileEditorManager.getInstance(project)
                fileEditorManager.openFiles.forEach {
                    clearFileStatus(fileEditorManager, it)
                }
            }
        }
    }

    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        // 只处理本插件自己的加载, 其他插件加载时不需要重建工具栏
        if (!isOwnPlugin(pluginDescriptor)) return

        for (project in ProjectUtil.getOpenProjects()) {
            val fileEditorManager = FileEditorManager.getInstance(project)

            application.executeOnPooledThread {
                fileEditorManager.openFiles.forEach {
                    initFileStatus(fileEditorManager, it)
                }
            }
        }
    }

    private fun isOwnPlugin(pluginDescriptor: IdeaPluginDescriptor): Boolean {
        return pluginDescriptor.pluginClassLoader === javaClass.classLoader
    }

}
