/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.jar.JarFile

/**
 * 采集校准档案注入口的**接线一致性**（2026-11-28；默认构建与带档案构建都跑）：编译进本变体的装配位形态
 * 与编译进来的提供者实现必须一致——要么都是「未注入」（恒 null、零个提供者），要么都是「有提供者」。
 * 两种形态各自的严格断言在条件源集里：src/testCaptureProfileOff（仅默认构建）/ src/testCaptureProfile（仅带属性构建）。
 */
class ProductCaptureProfileWiringTest {

    @Test
    fun compiledAssemblyFormMatchesCompiledProviders() {
        val implementors = providerImplementors()
        if (ProductCaptureProfileAssembly.injected) {
            assertEquals("带档案构建应恰好编进一个提供者实现", 1, implementors.size)
            assertTrue(ProductCaptureProfileAssembly.materialSource() != null)
        } else {
            assertTrue("未注入构建不得编进任何提供者实现: $implementors", implementors.isEmpty())
            assertTrue(ProductCaptureProfileAssembly.materialSource() == null)
        }
    }

    @Test
    fun manifestWiresTheLoadingPointPerVariant() {
        // 产品变体：进程入口 WorkToolApp（onCreate 装配）；labDebug：叠加层以 tools:replace 改为 LabApp
        //（不运行 WorkToolApp；没有 tools:replace 时清单合并按属性冲突报错）。
        val main = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(main.contains("""android:name=".WorkToolApp""""))
        val lab = File("src/labDebug/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(lab.contains("""android:name="cn.worktool.open.app.lab.LabApp""""))
        assertTrue(lab.contains("""tools:replace="android:name""""))
        assertTrue(lab.contains("""xmlns:tools="http://schemas.android.com/tools""""))
    }

    /** 本变体主类（目录或 AGP 打成的 classes.jar）里所有实现了提供者接口的类；不触发类初始化。 */
    private fun providerImplementors(): List<String> {
        val interfaceType = ProductCaptureProfileProvider::class.java
        val root = File(
            (interfaceType.protectionDomain?.codeSource?.location ?: error("no code source for $interfaceType")).toURI(),
        )
        val names: List<String> = when {
            root.isDirectory -> root.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .map { it.relativeTo(root).path.replace(File.separatorChar, '.').removeSuffix(".class") }
                .toList()
            root.isFile && root.extension == "jar" -> JarFile(root).use { jar ->
                jar.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".class") }
                    .map { it.name.removeSuffix(".class").replace('/', '.') }
                    .toList()
            }
            else -> error("unsupported main classes location: $root")
        }
        assertTrue("main classes expected, got nothing under $root", names.isNotEmpty())
        return names
            .mapNotNull { name ->
                val type = Class.forName(name, false, interfaceType.classLoader)
                type.takeIf { it != interfaceType && interfaceType.isAssignableFrom(it) }?.name
            }
            .sorted()
    }
}
