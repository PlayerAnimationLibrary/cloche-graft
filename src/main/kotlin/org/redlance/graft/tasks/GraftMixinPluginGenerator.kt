package org.redlance.graft.tasks

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Generates a minimal `IMixinConfigPlugin` class with direct `if` branches in
 * `shouldApplyMixin(String, String)` and a single `hasClass(String)` helper calling
 * `GraftMixinPlugin.class.getClassLoader().getResource(resourcePath) != null`.
 *
 * Zero ASM work at runtime, zero streams opened, zero static caches, zero loader API calls.
 */
internal object GraftMixinPluginGenerator {
    private const val MIXIN_PLUGIN_IFACE = "org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin"
    private const val CLASS_NODE = "org/objectweb/asm/tree/ClassNode"

    internal data class ClassProbe(
        val internalName: String,
        val negated: Boolean = false,
    ) {
        fun describe(): String = "${if (negated) "!" else ""}hasClass(\"$internalName.class\")"
    }

    fun generate(targetFqcn: String, rules: Map<String, List<ClassProbe>>): ByteArray {
        val owner = targetFqcn.replace('.', '/')

        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        cw.visit(
            Opcodes.V17,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
            owner,
            null,
            "java/lang/Object",
            arrayOf(MIXIN_PLUGIN_IFACE),
        )

        emitConstructor(cw)
        emitVoidMethod(cw, "onLoad", "(Ljava/lang/String;)V")
        emitNullMethod(cw, "getRefMapperConfig", "()Ljava/lang/String;")
        emitShouldApplyMixin(cw, owner, rules)
        emitVoidMethod(cw, "acceptTargets", "(Ljava/util/Set;Ljava/util/Set;)V")
        emitNullMethod(cw, "getMixins", "()Ljava/util/List;")
        emitVoidMethod(
            cw,
            "preApply",
            "(Ljava/lang/String;L$CLASS_NODE;Ljava/lang/String;Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;)V",
        )
        emitVoidMethod(
            cw,
            "postApply",
            "(Ljava/lang/String;L$CLASS_NODE;Ljava/lang/String;Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;)V",
        )
        emitHasClass(cw, owner)

        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun emitConstructor(cw: ClassWriter) {
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun emitVoidMethod(cw: ClassWriter, name: String, desc: String) {
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null)
        mv.visitCode()
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun emitNullMethod(cw: ClassWriter, name: String, desc: String) {
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null)
        mv.visitCode()
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitInsn(Opcodes.ARETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun emitShouldApplyMixin(cw: ClassWriter, owner: String, rules: Map<String, List<ClassProbe>>) {
        val mv = cw.visitMethod(
            Opcodes.ACC_PUBLIC,
            "shouldApplyMixin",
            "(Ljava/lang/String;Ljava/lang/String;)Z",
            null,
            null,
        )
        mv.visitCode()

        for ((mixinFqcn, probes) in rules) {
            if (probes.isEmpty()) continue
            val nextRule = Label()

            mv.visitLdcInsn(mixinFqcn)
            mv.visitVarInsn(Opcodes.ALOAD, 2)
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false)
            mv.visitJumpInsn(Opcodes.IFEQ, nextRule)

            if (probes.size == 1 && !probes[0].negated) {
                mv.visitLdcInsn("${probes[0].internalName}.class")
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "hasClass", "(Ljava/lang/String;)Z", false)
                mv.visitInsn(Opcodes.IRETURN)
            } else {
                val returnFalse = Label()
                for (probe in probes) {
                    mv.visitLdcInsn("${probe.internalName}.class")
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "hasClass", "(Ljava/lang/String;)Z", false)
                    mv.visitJumpInsn(if (probe.negated) Opcodes.IFNE else Opcodes.IFEQ, returnFalse)
                }
                mv.visitInsn(Opcodes.ICONST_1)
                mv.visitInsn(Opcodes.IRETURN)

                mv.visitLabel(returnFalse)
                mv.visitInsn(Opcodes.ICONST_0)
                mv.visitInsn(Opcodes.IRETURN)
            }

            mv.visitLabel(nextRule)
        }

        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitInsn(Opcodes.IRETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /**
     * ```java
     * private static boolean hasClass(String resourcePath) {
     *     return GraftMixinPlugin.class.getClassLoader().getResource(resourcePath) != null;
     * }
     * ```
     */
    private fun emitHasClass(cw: ClassWriter, owner: String) {
        val mv = cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "hasClass", "(Ljava/lang/String;)Z", null, null)
        mv.visitCode()
        val isNull = Label()

        mv.visitLdcInsn(Type.getObjectType(owner))
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "getResource", "(Ljava/lang/String;)Ljava/net/URL;", false)
        mv.visitJumpInsn(Opcodes.IFNULL, isNull)
        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitInsn(Opcodes.IRETURN)

        mv.visitLabel(isNull)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitInsn(Opcodes.IRETURN)

        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }
}
