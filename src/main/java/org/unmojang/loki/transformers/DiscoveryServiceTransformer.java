package org.unmojang.loki.transformers;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.unmojang.loki.Discovery;
import org.unmojang.loki.Loki;
import org.unmojang.loki.LokiUtil;

public class DiscoveryServiceTransformer extends LokiTransformer {

    private static final String OBJECT_MAPPER = "com/mojang/authlib/minecraft/client/ObjectMapper";

    protected boolean matches(String className) {
        return "com/mojang/authlib/services/MinecraftServicesDiscoveryService".equals(className);
    }

    protected boolean patch(ClassNode cn, String className) {
        String discovery = null;

        for (MethodNode mn : cn.methods) {
            if ("createDiscoverySupplier".equals(mn.name)
                    && ("(Ljava/net/Proxy;Lcom/mojang/authlib/Environment;)Ljava/util/function/Supplier;".equals(mn.desc)
                    || "(Ljava/net/Proxy;Lcom/mojang/authlib/Environment;Ljava/lang/String;)Ljava/util/function/Supplier;".equals(mn.desc))) {

                mn.instructions.clear();
                mn.tryCatchBlocks.clear();
                if (mn.localVariables != null) mn.localVariables.clear();

                InsnList insns = new InsnList();
                insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OBJECT_MAPPER, "create",
                        "()L" + OBJECT_MAPPER + ";", false));
                if (discovery == null) discovery = Discovery.getJson(null);
                // A class-file string holds at most 65535 bytes of modified UTF-8.
                final int chunk = 65535 / 3;
                for (int i = 0; i < discovery.length(); i += chunk) {
                    insns.add(new LdcInsnNode(discovery.substring(i, Math.min(i + chunk, discovery.length()))));
                    if (i > 0) insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String",
                            "concat", "(Ljava/lang/String;)Ljava/lang/String;", false));
                }
                insns.add(new LdcInsnNode(Type.getObjectType("com/mojang/authlib/services/response/discovery/DiscoveryResponse")));
                insns.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, OBJECT_MAPPER, "readValue",
                        "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false));
                insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "org/unmojang/loki/hooks/Hooks",
                        "constantSupplier", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
                insns.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/util/function/Supplier"));
                insns.add(new InsnNode(Opcodes.ARETURN));

                mn.instructions.add(insns);

                Loki.log.debug("Patching " + LokiUtil.getFqmn(className, mn.name, mn.desc));
            }
        }

        return discovery != null;
    }
}
