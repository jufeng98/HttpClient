package org.javamaster.httpclient.handler;

import com.google.common.collect.Lists;
import com.intellij.lang.injection.InjectedLanguageManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.impl.LightFilePointer;
import com.intellij.openapi.vfs.pointers.VirtualFilePointer;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiLanguageInjectionHost;
import com.intellij.psi.search.GlobalSearchScope;
import org.javamaster.httpclient.jsPlugin.support.HttpRequestHandlerApiDefinitionFilesHolder;
import org.javamaster.httpclient.jsPlugin.support.JavaScript;
import org.javamaster.httpclient.psi.HttpResponseScript;
import org.javamaster.httpclient.psi.HttpScriptBody;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/**
 * @author yudong
 */
public class JSElementResolveScopeProviderInvocationHandler implements InvocationHandler {

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        Class<?> returnType = method.getReturnType();
        if (returnType == GlobalSearchScope.class) {
            return args == null || args.length == 0 ? null : getElementResolveScope((PsiElement) args[0]);
        }

        // 不能对代理对象本身 method.invoke,否则 equals/hashCode 会再次进入 invoke 造成无限递归
        if (returnType == boolean.class) {
            return proxy == args[0];
        }
        if (returnType == int.class) {
            return System.identityHashCode(proxy);
        }
        if (returnType == String.class) {
            return toString();
        }

        return null;
    }

    @Override
    public String toString() {
        return JSElementResolveScopeProviderInvocationHandler.class.getSimpleName();
    }

    public @Nullable GlobalSearchScope getElementResolveScope(PsiElement element) {
        Project project = element.getProject();
        PsiLanguageInjectionHost injectionHost = InjectedLanguageManager.getInstance(project).getInjectionHost(element);
        if (!(injectionHost instanceof HttpScriptBody)) {
            return null;
        }

        HttpRequestHandlerApiDefinitionFilesHolder filesHolder = HttpRequestHandlerApiDefinitionFilesHolder.INSTANCE;

        LightFilePointer filePointer;
        if (insideResponseHandler(injectionHost)) {
            filePointer = filesHolder.getResponseLibraryFilePointer();
        } else {
            filePointer = filesHolder.getPreRequestLibraryFilePointer();
        }

        List<VirtualFile> virtualFiles = Lists.newArrayList();
        virtualFiles.add(filePointer.getFile());

        List<VirtualFile> commonLibs = getLibraryFiles(
                filesHolder.getCommonLibraryFilePointer(),
                filesHolder.getCryptoLibraryFilePointer(),
                filesHolder.getDynamicVariablesFilePointer()
        );

        virtualFiles.addAll(commonLibs);

        virtualFiles.addAll(JavaScript.INSTANCE.getCoreJsStubLib());

        return GlobalSearchScope.filesScope(project, virtualFiles);
    }

    private static List<VirtualFile> getLibraryFiles(VirtualFilePointer... filePointers) {
        return Arrays.stream(filePointers).map(VirtualFilePointer::getFile).toList();
    }

    private static boolean insideResponseHandler(PsiElement scriptBody) {
        return scriptBody.getParent() instanceof HttpResponseScript;
    }

}
