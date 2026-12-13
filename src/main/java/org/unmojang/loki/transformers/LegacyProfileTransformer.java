package org.unmojang.loki.transformers;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import org.unmojang.loki.Loki;
import org.unmojang.loki.LokiUtil;

public class LegacyProfileTransformer extends LokiTransformer {
    protected boolean matches(String name) {
        return "com/mojang/authlib/yggdrasil/YggdrasilMinecraftSessionService".equals(name)
                || name.indexOf('/') < 0 || "net/minecraft/client/Minecraft".equals(name)
                || "net/minecraft/server/integrated/IntegratedServer".equals(name)
                || name.startsWith("net/minecraft/client/resources/SkinManager$");
    }

    protected int writerFlags(String name) {
        return ClassWriter.COMPUTE_MAXS;
    }

    protected boolean patch(ClassNode cn, String name) {
        if ("com/mojang/authlib/yggdrasil/YggdrasilMinecraftSessionService".equals(name))
            return patchSession(cn);

        boolean integratedServer = "net/minecraft/server/MinecraftServer".equals(cn.superName);
        boolean changed = false;
        for (MethodNode mn : cn.methods) {
            if ("run".equals(mn.name) && "()V".equals(mn.desc)) {
                if (!patchTextureLookup(mn)) continue;
            } else if (integratedServer) {
                if (!opensLanPort(mn)) continue;
                mn.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,
                        "org/unmojang/loki/hooks/Hooks", "prepareLanHost", "()V", false));
            } else if (!captureHost(mn)) continue;

            Loki.log.debug("Patching " + LokiUtil.getFqmn(name, mn.name, mn.desc));
            changed = true;
        }
        return changed;
    }

    private static boolean patchSession(ClassNode cn) {
        MethodNode fill = null;
        MethodNode textures = null;
        for (MethodNode mn : cn.methods) {
            if (("fillGameProfile".equals(mn.name) || "fillProfileProperties".equals(mn.name))
                    && "(Lcom/mojang/authlib/GameProfile;Z)Lcom/mojang/authlib/GameProfile;".equals(mn.desc)
                    && hasStringEndingWith(mn, "/session/minecraft/profile/")) fill = mn;
            if ("getTextures".equals(mn.name)
                    && "(Lcom/mojang/authlib/GameProfile;Z)Ljava/util/Map;".equals(mn.desc)) textures = mn;
        }
        if (fill == null || textures == null) return false;

        // Request signed properties even when the client asks for an unsigned profile.
        InsnList forceSecure = new InsnList();
        forceSecure.add(new InsnNode(Opcodes.ICONST_1));
        forceSecure.add(new VarInsnNode(Opcodes.ISTORE, 2));
        fill.instructions.insert(forceSecure);
        Loki.log.debug("Patching " + LokiUtil.getFqmn(cn.name, fill.name, fill.desc));

        allowMissingTextures(textures);
        InsnList patch = new InsnList();
        patch.add(new VarInsnNode(Opcodes.ALOAD, 1));
        patch.add(new VarInsnNode(Opcodes.ILOAD, 2));
        patch.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "org/unmojang/loki/hooks/Hooks",
                "repairUnsignedTextures", "(Ljava/lang/Object;Z)V", false));
        textures.instructions.insert(patch);
        Loki.log.debug("Patching " + LokiUtil.getFqmn(cn.name, textures.name, textures.desc));
        return true;
    }

    private static int previousOpcode(AbstractInsnNode insn) {
        do {
            insn = insn.getPrevious();
        } while (insn != null && insn.getOpcode() < 0);
        return insn == null ? -1 : insn.getOpcode();
    }

    // 1.7.7 expects a mutable empty map for its fallback, but authlib throws on a missing property.
    private static void allowMissingTextures(MethodNode mn) {
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (insn.getOpcode() != Opcodes.NEW || previousOpcode(insn) != Opcodes.IFNONNULL) continue;
            TypeInsnNode allocation = (TypeInsnNode) insn;
            if (!"com/mojang/authlib/yggdrasil/InsecureTextureException".equals(allocation.desc)) continue;
            AbstractInsnNode dup = allocation.getNext();
            if (dup.getOpcode() != Opcodes.DUP || dup.getNext().getOpcode() != Opcodes.INVOKESPECIAL) continue;
            MethodInsnNode init = (MethodInsnNode) dup.getNext();
            if (!allocation.desc.equals(init.owner) || !"()V".equals(init.desc) || init.getNext().getOpcode() != Opcodes.ATHROW) continue;
            allocation.desc = "java/util/HashMap";
            init.owner = "java/util/HashMap";
            mn.instructions.set(init.getNext(), new InsnNode(Opcodes.ARETURN));
            return;
        }
    }

    private static boolean patchTextureLookup(MethodNode mn) {
        MethodInsnNode lookup = null;
        boolean checksPlayerId = false;
        boolean checksEmptyMap = false;
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (!(insn instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode) insn;
            if ("java/util/Map".equals(call.owner) && "isEmpty".equals(call.name)) checksEmptyMap = true;
            if ("java/util/UUID".equals(call.owner) && "equals".equals(call.name)) checksPlayerId = true;
            if (!"com/mojang/authlib/minecraft/MinecraftSessionService".equals(call.owner)) continue;
            // Leave clients with their own secure profile fallback alone.
            if ("fillProfileProperties".equals(call.name) && previousOpcode(call) != Opcodes.ICONST_0)
                return false;
            if (lookup == null && "getTextures".equals(call.name)
                    && "(Lcom/mojang/authlib/GameProfile;Z)Ljava/util/Map;".equals(call.desc)) lookup = call;
        }
        if (lookup == null || !checksPlayerId || !checksEmptyMap) return false;
        mn.instructions.insertBefore(lookup, new InsnNode(Opcodes.DUP2));
        mn.instructions.insertBefore(lookup, new MethodInsnNode(Opcodes.INVOKESTATIC,
                "org/unmojang/loki/hooks/Hooks", "fillSignedTextures", "(Ljava/lang/Object;Z)V", false));
        return true;
    }

    private static boolean opensLanPort(MethodNode mn) {
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode && "(Ljava/net/InetAddress;I)V".equals(((MethodInsnNode) insn).desc))
                return true;
        }
        return false;
    }

    private static boolean hasStringEndingWith(MethodNode mn, String value) {
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof LdcInsnNode)) continue;
            Object constant = ((LdcInsnNode) insn).cst;
            if (constant instanceof String && ((String) constant).endsWith(value)) return true;
        }
        return false;
    }

    // The local login packet passes the session profile directly to the integrated server.
    private static boolean captureHost(MethodNode mn) {
        if (!mn.desc.startsWith("(Ljava/lang/String;Ljava/lang/String;")
                || !hasStringEndingWith(mn, "Starting integrated server")) return false;
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (insn.getOpcode() != Opcodes.INVOKESPECIAL) continue;
            MethodInsnNode call = (MethodInsnNode) insn;
            if (!"<init>".equals(call.name) || !"(Lcom/mojang/authlib/GameProfile;)V".equals(call.desc)) continue;
            mn.instructions.insertBefore(call, new InsnNode(Opcodes.DUP));
            mn.instructions.insertBefore(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "org/unmojang/loki/hooks/Hooks", "rememberLanHost", "(Ljava/lang/Object;)V", false));
            return true;
        }
        return false;
    }
}
