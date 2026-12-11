package org.unmojang.loki.transformers;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import org.unmojang.loki.Loki;
import org.unmojang.loki.LokiUtil;

public class AllowMultiplayerTransformer extends LokiTransformer {

    protected boolean matches(String className) {
        return "com/mojang/authlib/yggdrasil/YggdrasilSocialInteractionsService".equals(className);
    }

    protected int writerFlags(String className) {
        return ClassWriter.COMPUTE_MAXS;
    }

    protected boolean patch(ClassNode cn, String className) {
        for (MethodNode constructor : cn.methods) {
            if (!"<init>".equals(constructor.name)
                    || !"(Lcom/mojang/authlib/yggdrasil/YggdrasilAuthenticationService;Ljava/lang/String;Lcom/mojang/authlib/Environment;)V".equals(constructor.desc)) continue;

            for (MethodNode mn : cn.methods) {
                if (!"serversAllowed".equals(mn.name) || !"()Z".equals(mn.desc)) continue;

                mn.instructions.clear();
                mn.tryCatchBlocks.clear();
                if (mn.localVariables != null) mn.localVariables.clear();

                mn.instructions.add(new InsnNode(Opcodes.ICONST_1));
                mn.instructions.add(new InsnNode(Opcodes.IRETURN));

                Loki.log.debug("Patching " + LokiUtil.getFqmn(className, mn.name, mn.desc));
                return true;
            }
            break;
        }
        return false;
    }
}
