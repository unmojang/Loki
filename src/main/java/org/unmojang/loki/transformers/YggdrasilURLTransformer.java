package org.unmojang.loki.transformers;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;
import org.unmojang.loki.Loki;
import org.unmojang.loki.LokiUtil;
import org.unmojang.loki.RequestInterceptor;

public class YggdrasilURLTransformer extends LokiTransformer {

    protected boolean matches(String className) {
        return !className.startsWith("org/unmojang/loki/"); // let's not patch ourselves
    }

    protected int writerFlags(String className) {
        return ClassWriter.COMPUTE_MAXS;
    }

    protected boolean patch(ClassNode cn, String className) {
        boolean changed = false;
        for (MethodNode mn : cn.methods) {
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof LdcInsnNode) {
                    LdcInsnNode ldc = (LdcInsnNode) insn;
                    if (!(ldc.cst instanceof String)) continue;
                    String target = RequestInterceptor.rewriteUrl((String) ldc.cst);
                    if (target.equals(ldc.cst)) continue;
                    ldc.cst = target;
                } else if (insn instanceof InvokeDynamicInsnNode) {
                    Object[] args = ((InvokeDynamicInsnNode) insn).bsmArgs;
                    if (args.length == 0 || !(args[0] instanceof String)) continue;
                    String target = RequestInterceptor.rewriteUrl((String) args[0]);
                    if (target.equals(args[0])) continue;
                    args[0] = target;
                } else continue;
                Loki.log.debug("Patching Yggdrasil URL in " + LokiUtil.getFqmn(className, mn.name, mn.desc));
                changed = true;
            }
        }
        return changed;
    }
}
