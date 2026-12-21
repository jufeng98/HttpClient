package org.javamaster.httpclient.jsPlugin.support

import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.PluginManager
import com.intellij.lang.Language
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.impl.LightFilePointer
import com.intellij.openapi.vfs.pointers.VirtualFilePointer
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiTreeUtil.findChildrenOfType
import com.intellij.psi.util.PsiTreeUtil.getChildOfType
import org.javamaster.httpclient.handler.JSElementResolveScopeProviderInvocationHandler
import org.javamaster.httpclient.jsPlugin.JsFacade
import org.javamaster.httpclient.logger.HttpRequestLogger.logInfo
import org.javamaster.httpclient.psi.HttpScriptBody
import org.javamaster.httpclient.utils.ReflectionUtils
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.*

/**
 * @author yudong
 */
object JavaScript {

    private const val JS_PLUGIN_ID = "JavaScript"

    private val pluginClassLoader by lazy {
        findClassLoaderForJs("com.intellij.lang.javascript.psi.JSCallExpression")
    }

    /**
     * IDEA 2026.3+ 将 JS 插件类拆分到多个模块 jar 中,主插件 ClassLoader
     * 由于 ResolveScopeManager 限制无法加载这些类,需要找到真正能加载 JS 类的 ClassLoader。
     */
    private fun findClassLoaderForJs(@Suppress("SameParameterValue") clzName: String): ClassLoader? {
        val candidates = mutableListOf<ClassLoader>()

        // getPluginDescriptorOrPlatformByClassName 标记了 ApiStatus.Internal, 用反射调用规避编译期依赖
        try {
            val coreClass = Class.forName("com.intellij.ide.plugins.PluginManagerCore")
            val method = coreClass.getMethod("getPluginDescriptorOrPlatformByClassName", String::class.java)
            val descriptor = method.invoke(null, clzName)
            if (descriptor is IdeaPluginDescriptor && descriptor.pluginId.idString == JS_PLUGIN_ID) {
                descriptor.pluginClassLoader?.let { candidates.add(it) }
            }
        } catch (_: Throwable) {
        }

        findPlugin()?.pluginClassLoader?.let { candidates.add(it) }

        Language.findLanguageByID("JavaScript")?.javaClass?.classLoader?.let { candidates.add(it) }

        return candidates.firstOrNull { loader ->
            try {
                loader.loadClass(clzName)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
        }
    }

    val clzJSCallExpression by lazy {
        loadClass("com.intellij.lang.javascript.psi.JSCallExpression", pluginClassLoader!!)
    }
    private val clzJSReferenceExpression by lazy {
        loadClass("com.intellij.lang.javascript.psi.JSReferenceExpression", pluginClassLoader!!)
    }
    private val clzJSArgumentList by lazy {
        loadClass("com.intellij.lang.javascript.psi.JSArgumentList", pluginClassLoader!!)
    }
    val clzJSLiteralExpression by lazy {
        loadClass("com.intellij.lang.javascript.psi.JSLiteralExpression", pluginClassLoader!!)
    }

    @Suppress("UNCHECKED_CAST")
    val coreJsStubLib by lazy {
        var method = findMethod(
            "com.intellij.lang.javascript.library.JSCorePredefinedLibrariesProvider",
            "getJavaScriptCorePredefinedLibraryFiles"
        )
        val files1 = method.invoke(null) as Set<VirtualFile>

        method = findMethod(
            "com.intellij.lang.javascript.library.JSCorePredefinedLibrariesProvider",
            "getES6CorePredefinedLibraryFiles"
        )
        val files2 = method.invoke(null) as Set<VirtualFile>

        val files = mutableSetOf<VirtualFile>()
        files.addAll(files1)
        files.addAll(files2)
        files
    }

    val jsLanguage by lazy {
        if (findPlugin() == null) return@lazy null
        Language.findLanguageByID("JavaScript")
    }

    fun referenceToJsVariable(element: PsiElement): Boolean? {
        if (pluginClassLoader == null) {
            return null
        }

        return clzJSLiteralExpression.isAssignableFrom(element.javaClass)
    }

    fun resolveJsVariable(
        variableName: String,
        project: Project,
        scriptBodyList: List<HttpScriptBody>,
    ): PsiElement? {
        if (pluginClassLoader == null) {
            return null
        }

        val injectedLanguageManager = InjectedLanguageManager.getInstance(project)
        return scriptBodyList
            .mapNotNull {
                val injectedPsiFiles = injectedLanguageManager.getInjectedPsiFiles(it)
                if (injectedPsiFiles.isNullOrEmpty()) {
                    return@mapNotNull null
                }

                // com.intellij.lang.javascript.psi.JSFile
                val jsFile = injectedPsiFiles[0].first

                resolveJsVariable(variableName, jsFile)
            }
            .firstOrNull()
    }

    fun resolveJsVariable(
        variableName: String,
        jsFile: PsiFile,
    ): PsiElement? {
        if (pluginClassLoader == null) {
            return null
        }

        return resolveJsVariable(variableName, jsFile as PsiElement)
    }

    private fun resolveJsVariable(variableName: String, jsFile: PsiElement): PsiElement? {
        val expressions = findChildrenOfType(jsFile, clzJSCallExpression)

        for (expression in expressions) {
            val dotExpression = getChildOfType(expression, clzJSReferenceExpression) ?: continue

            val arguments = getChildOfType(expression, clzJSArgumentList) ?: continue

            if (JsFacade.interestedExpressions.contains(dotExpression.text)) {
                return findArgumentName(variableName, arguments, clzJSLiteralExpression) ?: continue
            }
        }

        return null
    }

    private fun findArgumentName(variableName: String, arguments: PsiElement, clz: Class<PsiElement>): PsiElement? {
        val jsLiteralExpression = getChildOfType(arguments, clz) ?: return null

        val text = jsLiteralExpression.text
        if (text.substring(1, text.length - 1) == variableName) {
            return jsLiteralExpression
        }

        return null
    }

    private fun loadClass(clzName: String, loader: ClassLoader): Class<PsiElement> {
        @Suppress("UNCHECKED_CAST")
        return loader.loadClass(clzName) as Class<PsiElement>
    }

    private fun findPlugin(): IdeaPluginDescriptor? {
        val pluginId = PluginId.findId(JS_PLUGIN_ID) ?: return null
        return PluginManager.getInstance().findEnabledPlugin(pluginId)
    }

    fun createJsVariable(project: Project, injectedPsiFile: PsiFile, variableName: String): PsiElement? {
        if (pluginClassLoader == null) {
            return null
        }

        val loader = pluginClassLoader!!
        val clzJSExpressionStatement = loadClass("com.intellij.lang.javascript.psi.JSExpressionStatement", loader)

        val js = "request.variables.set('$variableName', '');\n"

        val psiFileFactory = PsiFileFactory.getInstance(project)

        val tmpFile = psiFileFactory.createFileFromText("dummy.js", jsLanguage!!, js)
        val newExpressionStatement = PsiTreeUtil.findChildOfType(tmpFile, clzJSExpressionStatement)!!

        val elementCopy = injectedPsiFile.add(newExpressionStatement)
        injectedPsiFile.add(newExpressionStatement.nextSibling)

        // Move the cursor into the quotation marks
        (elementCopy.lastChild as Navigatable).navigate(true)
        val caretModel =
            FileEditorManager.getInstance(project).selectedTextEditor?.caretModel ?: return newExpressionStatement
        caretModel.moveToOffset(caretModel.offset - 2)

        return newExpressionStatement
    }

    fun isTsLibraryNotInstalled(project: Project): Boolean {
        var declaredMethod = findMethod(
            "com.intellij.lang.javascript.library.JSPredefinedLibraryManager",
            "getPredefinedLibraryManager",
            Project::class.java
        )
        val jsPredefinedLibraryManager = declaredMethod.invoke(null, project)

        declaredMethod = findMethod(
            "com.intellij.lang.javascript.library.JSPredefinedLibraryManager",
            "getLibraryModels",
        )

        val scriptingLibraryModelSet = declaredMethod.invoke(jsPredefinedLibraryManager) as Set<*>

        return scriptingLibraryModelSet.none { it.toString().contains("HttpRequest PrePost Js Handler") }
    }

    fun installTsLibrary(project: Project) {
        val virtualFilePointers = createTsVirtualFilePointers()

        var declaredMethod = findMethod(
            "com.intellij.webcore.libraries.ScriptingLibraryModel",
            "createPredefinedLibrary",
            String::class.java,
            Array<VirtualFilePointer>::class.java,
            Boolean::class.javaPrimitiveType
        )
        val scriptingLibraryModel =
            declaredMethod.invoke(null, "HttpRequest PrePost Js Handler", virtualFilePointers, false)

        declaredMethod = findMethod(
            "com.intellij.lang.javascript.library.JSPredefinedLibraryManager",
            "getPredefinedLibraryManager",
            Project::class.java
        )
        val jsPredefinedLibraryManager = declaredMethod.invoke(null, project)

        declaredMethod = findMethod("com.intellij.lang.javascript.library.JSPredefinedLibraryManager", "getData")
        val jsPredefinedLibrariesData = declaredMethod.invoke(jsPredefinedLibraryManager)

        modifyJsPredefinedLibrariesData(jsPredefinedLibrariesData, scriptingLibraryModel, virtualFilePointers)
    }

    fun isElementScopeNoRegister(): Boolean {
        val extensionPoint = getElementScopeExtensionPoint() ?: return true

        val method = ReflectionUtils.findMethod(extensionPoint.javaClass, "getExtensionList")
        val extensionList = method.invoke(extensionPoint) as List<*>

        return extensionList.none { it.toString() == JSElementResolveScopeProviderInvocationHandler::class.java.simpleName }
    }

    fun registerElementScopeProvider() {
        val extensionPoint = getElementScopeExtensionPoint() ?: return

        // 2026.3+ JS 插件接口被拆到独立模块 jar,不同 ClassLoader 加载的同一接口 Class 对象不同。
        // 必须用扩展点自身 getExtensionClass() 返回的 Class 创建代理,
        // 否则 ExtensionPointImpl.checkExtensionType 的 isInstance 校验失败,注册抛出 RuntimeException。
        val getExtensionClassMethod = ReflectionUtils.findMethod(extensionPoint.javaClass, "getExtensionClass")
        val extensionClass = getExtensionClassMethod?.invoke(extensionPoint) as? Class<*> ?: return

        val myJSElementResolveScopeProvider = Proxy.newProxyInstance(
            extensionClass.classLoader,
            arrayOf(extensionClass),
            JSElementResolveScopeProviderInvocationHandler()
        )

        registerExtension(extensionPoint, myJSElementResolveScopeProvider)
    }

    private fun getElementScopeExtensionPoint(): Any? {
        val application = ApplicationManager.getApplication()
        val method = ReflectionUtils.findMethod(application.javaClass, "getExtensionArea") ?: return null
        val extensionArea = method.invoke(application)
        val getExtensionPointMethod =
            ReflectionUtils.findMethod(extensionArea.javaClass, "getExtensionPoint", String::class.java)
                ?: return null
        return getExtensionPointMethod.invoke(extensionArea, "JavaScript.elementScopeProvider")
    }

    fun registerExtension(extensionPoint: Any, extensionObj: Any) {
        val method = extensionPoint.javaClass.methods.first { it.name == "registerExtension" && it.parameterCount == 1 }
        method.isAccessible = true
        method.invoke(extensionPoint, extensionObj)

        logInfo("完成注册范围提供者 ${JSElementResolveScopeProviderInvocationHandler::class.java.simpleName}")
    }

    fun createTsVirtualFilePointers(): Array<LightFilePointer> {
        return arrayOf(
            HttpRequestHandlerApiDefinitionFilesHolder.commonLibraryFilePointer,
            HttpRequestHandlerApiDefinitionFilesHolder.dynamicVariablesFilePointer,
            HttpRequestHandlerApiDefinitionFilesHolder.cryptoLibraryFilePointer,
            HttpRequestHandlerApiDefinitionFilesHolder.responseLibraryFilePointer,
            HttpRequestHandlerApiDefinitionFilesHolder.preRequestLibraryFilePointer
        )
    }

    fun modifyJsPredefinedLibrariesData(
        jsPredefinedLibrariesData: Any,
        scriptingLibraryModel: Any,
        virtualFilePointers: Array<LightFilePointer>,
    ) {
        val virtualFiles = virtualFilePointers.map { it.file!! }.toSet()

        val jsPredefinedLibrariesDataClz = jsPredefinedLibrariesData.javaClass

        var declaredField = ReflectionUtils.findField(jsPredefinedLibrariesDataClz, "myLibraryModels")

        @Suppress("UNCHECKED_CAST")
        val models = declaredField.get(jsPredefinedLibrariesData) as Set<Any>

        val modelsNew = mutableSetOf<Any>()
        modelsNew.addAll(models)
        modelsNew.add(scriptingLibraryModel)

        declaredField.set(jsPredefinedLibrariesData, modelsNew)

        declaredField = ReflectionUtils.findField(jsPredefinedLibrariesDataClz, "myRequiredLibraryFilesForResolve")

        @Suppress("UNCHECKED_CAST")
        val myRequiredLibraryFilesForResolve = declaredField.get(jsPredefinedLibrariesData) as Set<VirtualFile>

        val myRequiredLibraryFilesForResolveNew = mutableSetOf<VirtualFile>()
        myRequiredLibraryFilesForResolveNew.addAll(myRequiredLibraryFilesForResolve)
        myRequiredLibraryFilesForResolveNew.addAll(virtualFiles)

        declaredField.set(jsPredefinedLibrariesData, myRequiredLibraryFilesForResolveNew)

        declaredField = ReflectionUtils.findField(jsPredefinedLibrariesDataClz, "myRequiredLibraryFilesForResolveES5")

        @Suppress("UNCHECKED_CAST")
        val myRequiredLibraryFilesForResolveES5 = declaredField.get(jsPredefinedLibrariesData) as Set<VirtualFile>

        val myRequiredLibraryFilesForResolveES5New = mutableSetOf<VirtualFile>()
        myRequiredLibraryFilesForResolveES5New.addAll(myRequiredLibraryFilesForResolveES5)
        myRequiredLibraryFilesForResolveES5New.addAll(virtualFiles)

        declaredField.set(jsPredefinedLibrariesData, myRequiredLibraryFilesForResolveES5New)

        declaredField = ReflectionUtils.findField(jsPredefinedLibrariesDataClz, "myLibraryFilesForResolve")

        @Suppress("UNCHECKED_CAST")
        val myLibraryFilesForResolve =
            declaredField.get(jsPredefinedLibrariesData) as NotNullLazyValue<Set<VirtualFile>>

        val myLibraryFilesForResolveNew = NotNullLazyValue.lazy<MutableSet<VirtualFile>> {
            val result = mutableSetOf<VirtualFile>()
            result.addAll(myLibraryFilesForResolve.get())
            result.addAll(virtualFiles)
            Collections.unmodifiableSet<VirtualFile>(result)
        }

        declaredField.set(jsPredefinedLibrariesData, myLibraryFilesForResolveNew)

        declaredField = ReflectionUtils.findField(jsPredefinedLibrariesDataClz, "myLibraryFiles")

        @Suppress("UNCHECKED_CAST")
        val myLibraryFiles =
            declaredField.get(jsPredefinedLibrariesData) as NotNullLazyValue<Set<VirtualFile>>

        val myLibraryFilesNew = NotNullLazyValue.lazy<MutableSet<VirtualFile>> {
            val result = mutableSetOf<VirtualFile>()
            result.addAll(myLibraryFiles.get())
            result.addAll(virtualFiles)
            Collections.unmodifiableSet<VirtualFile>(result)
        }

        declaredField.set(jsPredefinedLibrariesData, myLibraryFilesNew)

        logInfo("完成注册 HttpRequest PrePost Js Handler 库")
    }

    fun isAvailable(): Boolean {
        return pluginClassLoader != null
    }

    /**
     * 2026.3+ JS 插件类被拆到多个模块 jar，每个模块有独立的 ClassLoader。
     * 收集所有模块 ClassLoader，加载类时逐个尝试，避免 ClassNotFoundException。
     */
    private val jsClassLoaders by lazy {
        val loaders = mutableListOf<ClassLoader>()

        findPlugin()?.pluginClassLoader?.let { loaders.add(it) }
        pluginClassLoader?.let { loaders.add(it) }
        Language.findLanguageByID("JavaScript")?.javaClass?.classLoader?.let { loaders.add(it) }

        try {
            val descriptor = findPlugin()
            if (descriptor != null) {
                val getContentModules = ReflectionUtils.findMethod(descriptor.javaClass, "getContentModules")
                val modules = getContentModules?.invoke(descriptor) as? List<*>
                modules?.forEach { module ->
                    if (module == null) return@forEach
                    try {
                        val getLoader = ReflectionUtils.findMethod(module.javaClass, "getPluginClassLoader")
                        (getLoader?.invoke(module) as? ClassLoader)?.let { loaders.add(it) }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }

        loaders.distinct()
    }

    private fun findMethod(className: String, methodName: String, vararg parameterTypes: Class<*>?): Method {
        val clz = jsClassLoaders.firstNotNullOfOrNull { loader ->
            try {
                loader.loadClass(className)
            } catch (_: ClassNotFoundException) {
                null
            }
        } ?: throw ClassNotFoundException(className)

        return ReflectionUtils.findMethod(clz, methodName, *parameterTypes)
            ?: throw NoSuchMethodException("$className.$methodName")
    }
}
