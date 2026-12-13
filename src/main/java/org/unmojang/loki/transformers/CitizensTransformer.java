package org.unmojang.loki.transformers;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import org.unmojang.loki.Loki;
import org.unmojang.loki.LokiUtil;
import org.unmojang.loki.RequestInterceptor;

public class CitizensTransformer extends LokiTransformer {
    protected boolean matches(String className) {
        return "net/citizensnpcs/Settings$Setting".equals(className) && !RequestInterceptor.isMojang();
    }

    protected boolean patch(ClassNode cn, String className) {
        boolean changed = false;
        for (MethodNode mn : cn.methods) {
            if (!"loadFromKey".equals(mn.name) && !"setAtKey".equals(mn.name)) continue;
            if (!"(Lnet/citizensnpcs/api/util/DataKey;)V".equals(mn.desc)
                    && !"(Lorg/bukkit/configuration/file/YamlConfiguration;)V".equals(mn.desc)) continue;

            // Keep the transformed default out of config.yml so it follows route changes.
            InsnList insns = new InsnList();
            LabelNode proceed = new LabelNode();
            insns.add(new LdcInsnNode("general.authlib.profile-url"));
            insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
            insns.add(new FieldInsnNode(Opcodes.GETFIELD, className, "path", "Ljava/lang/String;"));
            insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false));
            insns.add(new JumpInsnNode(Opcodes.IFEQ, proceed));
            insns.add(new InsnNode(Opcodes.RETURN));
            insns.add(proceed);
            mn.instructions.insert(insns);

            Loki.log.debug("Patching " + LokiUtil.getFqmn(className, mn.name, mn.desc));
            changed = true;
        }
        return changed;
    }
}
