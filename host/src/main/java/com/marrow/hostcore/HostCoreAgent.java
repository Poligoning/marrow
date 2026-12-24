package com.marrow.hostcore;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.jar.JarFile;

/**
 * Unified pure Java 8 {@code -javaagent} entrypoint for Marrow across Minecraft
 * 1.7.10, 1.21.1, and 26.1.2 (Java 8..21 JNI and Java 22+ FFM via multi-release JAR).
 *
 * <p>Kept strictly free of static references to {@code com.marrow.bridge.*} so
 * {@link #premain(String, Instrumentation)} appends {@code marrow-bridge-core.jar}
 * to the bootstrap classloader search path before any bridge class links.
 */
public final class HostCoreAgent {
    /** File name of the bootstrap bridge JAR paired with {@code marrow-agent-core.jar}. */
    public static final String BRIDGE_JAR_NAME = "marrow-bridge-core.jar";

    private static final String EMBEDDED_BRIDGE_RESOURCE = "/META-INF/" + BRIDGE_JAR_NAME;
    private static final String BRIDGE_CLASS_NAME = "com.marrow.bridge.MarrowBridge";
    private static final String BOOT_CLASS_NAME = "com.marrow.hostcore.HostCoreAgent$Boot";
    private static final byte[] EMPTY_BYTES = new byte[0];

    /** Internal JVM name of LWJGL 3's GLFW entry-point class. */
    public static final String GLFW_INTERNAL_NAME = "org/lwjgl/glfw/GLFW";
    /** Internal JVM name of LWJGL 3's SDL3 video/window entry-point class. */
    public static final String SDL_VIDEO_INTERNAL_NAME = "org/lwjgl/sdl/SDLVideo";
    /** Internal JVM name of LWJGL 3's SDL3 mouse/cursor entry-point class. */
    public static final String SDL_MOUSE_INTERNAL_NAME = "org/lwjgl/sdl/SDLMouse";
    /** Internal JVM name of LWJGL 3's SDL3 clipboard entry-point class. */
    public static final String SDL_CLIPBOARD_INTERNAL_NAME = "org/lwjgl/sdl/SDLClipboard";
    /** Internal JVM name of LWJGL 3's SDL3 miscellaneous entry-point class. */
    public static final String SDL_MISC_INTERNAL_NAME = "org/lwjgl/sdl/SDLMisc";
    /** Internal JVM name of LWJGL 3's SDL3 message box entry-point class. */
    public static final String SDL_MESSAGE_BOX_INTERNAL_NAME = "org/lwjgl/sdl/SDLMessageBox";
    private static final String SDL_PROPERTIES_INTERNAL_NAME = "org/lwjgl/sdl/SDLProperties";

    // SDL3 window flag and property constants verified against org.lwjgl.sdl.SDLVideo (Minecraft 26.4.1).
    static final long SDL_WINDOW_FULLSCREEN = 0x0000000000000001L;
    static final long SDL_WINDOW_HIDDEN = 0x0000000000000008L;
    static final long SDL_WINDOW_BORDERLESS = 0x0000000000000010L;
    static final long SDL_WINDOW_RESIZABLE = 0x0000000000000020L;
    static final long SDL_WINDOW_MAXIMIZED = 0x0000000000000080L;
    static final long SDL_WINDOW_MOUSE_GRABBED = 0x0000000000000100L;
    static final long SDL_WINDOW_ALWAYS_ON_TOP = 0x0000000000010000L;
    static final long SDL_WINDOW_KEYBOARD_GRABBED = 0x0000000000100000L;
    static final long SDL_WINDOW_NOT_FOCUSABLE = 0x0000000080000000L;
    static final long SDL_WINDOW_HEADLESS_SET_MASK = SDL_WINDOW_HIDDEN
        | SDL_WINDOW_BORDERLESS
        | SDL_WINDOW_NOT_FOCUSABLE;
    static final long SDL_WINDOW_HEADLESS_CLEAR_MASK = SDL_WINDOW_FULLSCREEN
        | SDL_WINDOW_RESIZABLE
        | SDL_WINDOW_MAXIMIZED
        | SDL_WINDOW_MOUSE_GRABBED
        | SDL_WINDOW_KEYBOARD_GRABBED
        | SDL_WINDOW_ALWAYS_ON_TOP;

    private static final String SDL_PROP_WINDOW_CREATE_HIDDEN = "SDL.window.create.hidden";
    private static final String SDL_PROP_WINDOW_CREATE_BORDERLESS = "SDL.window.create.borderless";
    private static final String SDL_PROP_WINDOW_CREATE_RESIZABLE = "SDL.window.create.resizable";
    private static final String SDL_PROP_WINDOW_CREATE_FOCUSABLE = "SDL.window.create.focusable";
    private static final String SDL_PROP_WINDOW_CREATE_FULLSCREEN = "SDL.window.create.fullscreen";
    private static final String SDL_PROP_WINDOW_CREATE_MAXIMIZED = "SDL.window.create.maximized";
    private static final String SDL_PROP_WINDOW_CREATE_MOUSE_GRABBED = "SDL.window.create.mouse_grabbed";

    private static final String BRIDGE_INTERNAL_NAME = "com/marrow/bridge/MarrowBridge";
    private static final String MOJANG_KEY_MAPPING = "net/minecraft/client/KeyMapping";
    private static final String MCP_KEY_BINDING_17 = "net/minecraft/client/settings/KeyBinding";

    private static final int GLFW_FOCUSED = 0x00020001;
    private static final int GLFW_VISIBLE = 0x00020004;
    private static final int GLFW_AUTO_ICONIFY = 0x00020006;
    private static final int GLFW_FOCUS_ON_SHOW = 0x0002000C;
    private static final int GLFW_CURSOR_DISABLED = 0x00034003;
    private static final List<ClassFileHooker.Hook> HEADLESS_GLFW_HOOKS = buildHeadlessGlfwHooks();
    private static final AtomicLong PREMAIN_NS = new AtomicLong();

    /** Returns the monotonic {@code System.nanoTime()} captured at agent {@code premain}, or {@code 0L} if unset. */
    static long premainNanoTime() {
        return PREMAIN_NS.get();
    }

    private static final String[] EXCLUDED_PREFIXES = {
        "java/",
        "javax/",
        "sun/",
        "jdk/",
        "com/sun/",
        "com/marrow/"
    };

    private static List<ClassFileHooker.Hook> buildHeadlessGlfwHooks() {
        List<ClassFileHooker.Hook> hooks = new ArrayList<>(13);
        int[] falseHints = { GLFW_VISIBLE, GLFW_FOCUSED, GLFW_FOCUS_ON_SHOW, GLFW_AUTO_ICONIFY };
        String[] createDescs = {
            "(IILjava/lang/CharSequence;JJ)J",
            "(IILjava/nio/ByteBuffer;JJ)J"
        };
        ClassFileHooker.Arg zero = ClassFileHooker.Arg.iconst(0);
        for (String desc : createDescs) {
            for (int hint : falseHints) {
                hooks.add(ClassFileHooker.Hook.head(
                    "glfwCreateWindow", desc, GLFW_INTERNAL_NAME, "glfwWindowHint", "(II)V",
                    ClassFileHooker.Arg.iconst(hint), zero
                ).asOptional());
            }
        }
        ClassFileHooker.Arg one = ClassFileHooker.Arg.iconst(1);
        for (String m : new String[] { "glfwShowWindow", "glfwFocusWindow", "glfwRequestWindowAttention", "glfwRestoreWindow" }) {
            hooks.add(ClassFileHooker.Hook.headVeto(
                m, "(J)V", "java/lang/Boolean", "logicalAnd", "(ZZ)Z", one, one
            ).asOptional());
        }
        // Veto glfwSetInputMode(window, mode, GLFW_CURSOR_DISABLED) when compare == 0 (invertVeto = true).
        hooks.add(ClassFileHooker.Hook.headVeto(
            "glfwSetInputMode", "(JII)V", "java/lang/Integer", "compare", "(II)I",
            true, false, ClassFileHooker.Arg.iload(3), ClassFileHooker.Arg.iconst(GLFW_CURSOR_DISABLED)
        ).asOptional());
        return List.copyOf(hooks);
    }

    /**
     * Patches {@code org/lwjgl/glfw/GLFW} bytecode so headless runs always force hidden,
     * unfocused window hints before {@code glfwCreateWindow}, veto window show/focus/restore/attention
     * calls, and suppress {@code GLFW_CURSOR_DISABLED} grabs.
     *
     * @return patched classfile bytes, or {@code null} when no target method matched or input is {@code null}
     */
    public static byte[] patchHeadlessGlfw(byte[] classfileBuffer) {
        if (classfileBuffer == null) {
            return null;
        }
        return ClassFileHooker.apply(classfileBuffer, HEADLESS_GLFW_HOOKS, List.of(), ClassFileHooker.offlineResolver(null));
    }

    /** Returns {@code true} when {@code internalName} is an SDL3 class patched in headless mode. */
    static boolean isHeadlessSdlClass(String internalName) {
        return SDL_VIDEO_INTERNAL_NAME.equals(internalName)
            || SDL_MOUSE_INTERNAL_NAME.equals(internalName)
            || SDL_CLIPBOARD_INTERNAL_NAME.equals(internalName)
            || SDL_MISC_INTERNAL_NAME.equals(internalName)
            || SDL_MESSAGE_BOX_INTERNAL_NAME.equals(internalName);
    }

    /** Returns {@code true} when {@code internalName} is any windowing/desktop class patched in headless mode. */
    static boolean isHeadlessTargetClass(String internalName) {
        return GLFW_INTERNAL_NAME.equals(internalName) || isHeadlessSdlClass(internalName);
    }

    private static MethodTransform replaceCode(Consumer<CodeBuilder> emitter) {
        return (mb, me) -> {
            if (me instanceof CodeModel) {
                mb.withCode(emitter);
            } else {
                mb.with(me);
            }
        };
    }

    private static MethodTransform prependSdlWindowFlags(int flagsSlot) {
        long keepMask = ~SDL_WINDOW_HEADLESS_CLEAR_MASK;
        long setMask = SDL_WINDOW_HEADLESS_SET_MASK;
        return MethodTransform.transformingCode(new CodeTransform() {
            @Override
            public void atStart(CodeBuilder cb) {
                cb.lload(flagsSlot);
                cb.loadConstant(keepMask);
                cb.land();
                cb.loadConstant(setMask);
                cb.lor();
                cb.lstore(flagsSlot);
            }

            @Override
            public void accept(CodeBuilder cb, CodeElement el) {
                cb.with(el);
            }
        });
    }

    private static MethodTransform prependSdlWindowProperties() {
        ClassDesc cdProps = ClassDesc.ofInternalName(SDL_PROPERTIES_INTERNAL_NAME);
        MethodTypeDesc mtdSetBool = MethodTypeDesc.ofDescriptor("(ILjava/lang/CharSequence;Z)Z");
        return MethodTransform.transformingCode(new CodeTransform() {
            @Override
            public void atStart(CodeBuilder cb) {
                Label skip = cb.newLabel();
                cb.iload(0);
                cb.ifeq(skip);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_HIDDEN, true);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_BORDERLESS, true);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_RESIZABLE, false);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_FOCUSABLE, false);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_FULLSCREEN, false);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_MAXIMIZED, false);
                emitSetBool(cb, cdProps, mtdSetBool, SDL_PROP_WINDOW_CREATE_MOUSE_GRABBED, false);
                cb.labelBinding(skip);
            }

            private void emitSetBool(
                CodeBuilder cb, ClassDesc owner, MethodTypeDesc desc, String prop, boolean value
            ) {
                cb.iload(0);
                cb.loadConstant(prop);
                if (value) {
                    cb.iconst_1();
                } else {
                    cb.iconst_0();
                }
                cb.invokestatic(owner, "SDL_SetBooleanProperty", desc);
                cb.pop();
            }

            @Override
            public void accept(CodeBuilder cb, CodeElement el) {
                cb.with(el);
            }
        });
    }

    private static ClassFile headlessClassFile(ClassLoader loader) {
        ClassHierarchyResolver resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
        return ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
    }

    private static boolean isSuppressedSdlVideoReturnTrue(String name, String desc) {
        return switch (name) {
            case "SDL_ShowWindow", "SDL_RaiseWindow", "SDL_RestoreWindow", "SDL_MaximizeWindow" ->
                "(J)Z".equals(desc);
            case "SDL_FlashWindow" -> "(JI)Z".equals(desc);
            case "SDL_SetWindowMouseGrab", "SDL_SetWindowKeyboardGrab", "SDL_SetWindowFullscreen",
                 "SDL_SetWindowFocusable", "SDL_SetWindowAlwaysOnTop" -> "(JZ)Z".equals(desc);
            case "SDL_SetWindowFullscreenMode" -> "(JLorg/lwjgl/sdl/SDL_DisplayMode;)Z".equals(desc);
            case "nSDL_SetWindowFullscreenMode" -> "(JJ)Z".equals(desc);
            case "SDL_ShowWindowSystemMenu" -> "(JII)Z".equals(desc);
            default -> false;
        };
    }

    /**
     * Patches {@code org/lwjgl/sdl/SDLVideo} bytecode so headless runs force
     * {@code SDL_WINDOW_HIDDEN | SDL_WINDOW_BORDERLESS | SDL_WINDOW_NOT_FOCUSABLE} (and clear fullscreen,
     * resizable, maximized, grab, and always-on-top flags) on window creation, and suppress window show, raise, restore,
     * maximize, flash, grab, fullscreen, focusable, always-on-top, and system-menu calls.
     *
     * @return patched classfile bytes, or {@code null} when {@code classfileBuffer} is {@code null}
     *         or required {@code SDL_CreateWindow} / {@code SDL_ShowWindow} methods are missing
     */
    public static byte[] patchHeadlessSdlVideo(byte[] classfileBuffer) {
        return patchHeadlessSdlVideo(classfileBuffer, null);
    }

    static byte[] patchHeadlessSdlVideo(byte[] classfileBuffer, ClassLoader loader) {
        if (classfileBuffer == null) {
            return null;
        }
        ClassFile cf = headlessClassFile(loader);
        ClassModel model = cf.parse(classfileBuffer);
        boolean[] matchedCreate = { false };
        boolean[] matchedShow = { false };
        byte[] out = cf.transformClass(model, new ClassTransform() {
            @Override
            public void accept(ClassBuilder cb, ClassElement ce) {
                if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                    String name = mm.methodName().stringValue();
                    String desc = mm.methodType().stringValue();
                    if ("SDL_CreateWindow".equals(name)
                        && ("(Ljava/lang/CharSequence;IIJ)J".equals(desc)
                            || "(Ljava/nio/ByteBuffer;IIJ)J".equals(desc))) {
                        matchedCreate[0] = true;
                        cb.transformMethod(mm, prependSdlWindowFlags(3));
                        return;
                    }
                    if ("nSDL_CreateWindow".equals(name) && "(JIIJ)J".equals(desc)) {
                        matchedCreate[0] = true;
                        cb.transformMethod(mm, prependSdlWindowFlags(4));
                        return;
                    }
                    if ("SDL_CreateWindowWithProperties".equals(name) && "(I)J".equals(desc)) {
                        cb.transformMethod(mm, prependSdlWindowProperties());
                        return;
                    }
                    if (isSuppressedSdlVideoReturnTrue(name, desc)) {
                        if ("SDL_ShowWindow".equals(name)) {
                            matchedShow[0] = true;
                        }
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.iconst_1();
                            code.ireturn();
                        }));
                        return;
                    }
                }
                cb.with(ce);
            }
        });
        return (matchedCreate[0] && matchedShow[0]) ? out : null;
    }

    /**
     * Patches {@code org/lwjgl/sdl/SDLMouse} bytecode so headless runs never warp, capture,
     * grab in relative mode, hide, show, or replace the user's OS cursor.
     *
     * @return patched classfile bytes, or {@code null} when {@code classfileBuffer} is {@code null}
     *         or required {@code SDL_WarpMouseInWindow} / {@code SDL_SetWindowRelativeMouseMode} methods are missing
     */
    public static byte[] patchHeadlessSdlMouse(byte[] classfileBuffer) {
        return patchHeadlessSdlMouse(classfileBuffer, null);
    }

    static byte[] patchHeadlessSdlMouse(byte[] classfileBuffer, ClassLoader loader) {
        if (classfileBuffer == null) {
            return null;
        }
        ClassFile cf = headlessClassFile(loader);
        ClassModel model = cf.parse(classfileBuffer);
        boolean[] matchedWarp = { false };
        boolean[] matchedRel = { false };
        byte[] out = cf.transformClass(model, new ClassTransform() {
            @Override
            public void accept(ClassBuilder cb, ClassElement ce) {
                if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                    String name = mm.methodName().stringValue();
                    String desc = mm.methodType().stringValue();
                    if ("SDL_WarpMouseInWindow".equals(name) && "(JFF)V".equals(desc)) {
                        matchedWarp[0] = true;
                        cb.transformMethod(mm, replaceCode(CodeBuilder::return_));
                        return;
                    }
                    boolean retTrue = switch (name) {
                        case "SDL_WarpMouseGlobal" -> "(FF)Z".equals(desc);
                        case "SDL_SetWindowRelativeMouseMode" -> "(JZ)Z".equals(desc);
                        case "SDL_CaptureMouse" -> "(Z)Z".equals(desc);
                        case "SDL_HideCursor", "SDL_ShowCursor" -> "()Z".equals(desc);
                        case "SDL_SetCursor" -> "(J)Z".equals(desc);
                        default -> false;
                    };
                    if (retTrue) {
                        if ("SDL_SetWindowRelativeMouseMode".equals(name)) {
                            matchedRel[0] = true;
                        }
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.iconst_1();
                            code.ireturn();
                        }));
                        return;
                    }
                }
                cb.with(ce);
            }
        });
        return (matchedWarp[0] && matchedRel[0]) ? out : null;
    }

    /**
     * Patches {@code org/lwjgl/sdl/SDLClipboard} bytecode so headless runs keep clipboard
     * reads and writes inside {@code MarrowBridge}'s bootstrap-visible in-memory buffer instead
     * of touching the user's OS clipboard.
     *
     * @return patched classfile bytes, or {@code null} when {@code classfileBuffer} is {@code null}
     *         or required {@code SDL_GetClipboardText} / {@code SDL_SetClipboardText} methods are missing
     */
    public static byte[] patchHeadlessSdlClipboard(byte[] classfileBuffer) {
        return patchHeadlessSdlClipboard(classfileBuffer, null);
    }

    static byte[] patchHeadlessSdlClipboard(byte[] classfileBuffer, ClassLoader loader) {
        if (classfileBuffer == null) {
            return null;
        }
        ClassFile cf = headlessClassFile(loader);
        ClassModel model = cf.parse(classfileBuffer);
        ClassDesc cdBridge = ClassDesc.ofInternalName(BRIDGE_INTERNAL_NAME);
        boolean[] matchedGet = { false };
        boolean[] matchedSet = { false };
        byte[] out = cf.transformClass(model, new ClassTransform() {
            @Override
            public void accept(ClassBuilder cb, ClassElement ce) {
                if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                    String name = mm.methodName().stringValue();
                    String desc = mm.methodType().stringValue();
                    if ("SDL_SetClipboardText".equals(name)
                        && ("(Ljava/nio/ByteBuffer;)Z".equals(desc)
                            || "(Ljava/lang/CharSequence;)Z".equals(desc))) {
                        matchedSet[0] = true;
                        MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(desc);
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.aload(0);
                            code.invokestatic(cdBridge, "setHeadlessClipboardText", mtd);
                            code.ireturn();
                        }));
                        return;
                    }
                    if ("SDL_GetClipboardText".equals(name) && "()Ljava/lang/String;".equals(desc)) {
                        matchedGet[0] = true;
                        MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(desc);
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.invokestatic(cdBridge, "getHeadlessClipboardText", mtd);
                            code.areturn();
                        }));
                        return;
                    }
                    if ("SDL_HasClipboardText".equals(name) && "()Z".equals(desc)) {
                        MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(desc);
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.invokestatic(cdBridge, "hasHeadlessClipboardText", mtd);
                            code.ireturn();
                        }));
                        return;
                    }
                    if ("SDL_ClearClipboardData".equals(name) && "()Z".equals(desc)) {
                        MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(desc);
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.invokestatic(cdBridge, "clearHeadlessClipboardData", mtd);
                            code.ireturn();
                        }));
                        return;
                    }
                    if ("nSDL_SetClipboardText".equals(name) && "(J)Z".equals(desc)) {
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.iconst_1();
                            code.ireturn();
                        }));
                        return;
                    }
                    if ("nSDL_GetClipboardText".equals(name) && "()J".equals(desc)) {
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.lconst_0();
                            code.lreturn();
                        }));
                        return;
                    }
                }
                cb.with(ce);
            }
        });
        return (matchedGet[0] && matchedSet[0]) ? out : null;
    }

    /**
     * Patches {@code org/lwjgl/sdl/SDLMisc} bytecode so {@code SDL_OpenURL} (used by
     * {@code Blaze3D.openUri} and {@code Blaze3D.openPath}) never launches a browser or
     * desktop application in headless mode.
     *
     * @return patched classfile bytes, or {@code null} when {@code classfileBuffer} is {@code null}
     *         or no {@code SDL_OpenURL} overload matched
     */
    public static byte[] patchHeadlessSdlMisc(byte[] classfileBuffer) {
        return patchHeadlessSdlMisc(classfileBuffer, null);
    }

    static byte[] patchHeadlessSdlMisc(byte[] classfileBuffer, ClassLoader loader) {
        if (classfileBuffer == null) {
            return null;
        }
        ClassFile cf = headlessClassFile(loader);
        ClassModel model = cf.parse(classfileBuffer);
        ClassDesc cdBridge = ClassDesc.ofInternalName(BRIDGE_INTERNAL_NAME);
        boolean[] matched = { false };
        byte[] out = cf.transformClass(model, new ClassTransform() {
            @Override
            public void accept(ClassBuilder cb, ClassElement ce) {
                if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                    String name = mm.methodName().stringValue();
                    String desc = mm.methodType().stringValue();
                    if ("SDL_OpenURL".equals(name)
                        && ("(Ljava/lang/CharSequence;)Z".equals(desc)
                            || "(Ljava/nio/ByteBuffer;)Z".equals(desc))) {
                        matched[0] = true;
                        MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(desc);
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.aload(0);
                            code.invokestatic(cdBridge, "suppressHeadlessOpenUrl", mtd);
                            code.ireturn();
                        }));
                        return;
                    }
                    if ("nSDL_OpenURL".equals(name) && "(J)Z".equals(desc)) {
                        matched[0] = true;
                        cb.transformMethod(mm, replaceCode(code -> {
                            code.iconst_1();
                            code.ireturn();
                        }));
                        return;
                    }
                }
                cb.with(ce);
            }
        });
        return matched[0] ? out : null;
    }

    /**
     * Patches {@code org/lwjgl/sdl/SDLMessageBox} bytecode so a headless run shows no dialog, as on a fatal startup
     * error. The text goes to stderr and every form reports that the box was not shown, so {@code MessageBox.error}
     * returns at once and {@code MessageBox.errorWithContinue} answers "do not continue".
     *
     * @return patched classfile bytes, or {@code null} when {@code classfileBuffer} is {@code null}
     *         or required {@code SDL_ShowMessageBox} / {@code SDL_ShowSimpleMessageBox} methods are missing
     */
    public static byte[] patchHeadlessSdlMessageBox(byte[] classfileBuffer) {
        return patchHeadlessSdlMessageBox(classfileBuffer, null);
    }

    static byte[] patchHeadlessSdlMessageBox(byte[] classfileBuffer, ClassLoader loader) {
        if (classfileBuffer == null) {
            return null;
        }
        ClassFile cf = headlessClassFile(loader);
        boolean[] matched = { false, false };
        byte[] out = cf.transformClass(cf.parse(classfileBuffer), (cb, ce) -> {
            if (ce instanceof MethodModel mm && mm.code().isPresent()) {
                String name = mm.methodName().stringValue();
                Consumer<CodeBuilder> report = reportMessageBox(name, mm.methodType().stringValue());
                if (report != null) {
                    matched[0] |= name.equals("SDL_ShowMessageBox");
                    matched[1] |= name.equals("SDL_ShowSimpleMessageBox");
                    cb.transformMethod(mm, replaceCode(report));
                    return;
                }
            }
            cb.with(ce);
        });
        return (matched[0] && matched[1]) ? out : null;
    }

    /** The body that replaces one form of a message box, or {@code null} for any other method. */
    private static Consumer<CodeBuilder> reportMessageBox(String name, String desc) {
        ClassDesc bridge = ClassDesc.ofInternalName(BRIDGE_INTERNAL_NAME);
        MethodTypeDesc text = MethodTypeDesc.ofDescriptor("(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Z");
        MethodTypeDesc utf8 = MethodTypeDesc.ofDescriptor("(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)Z");
        Consumer<CodeBuilder> load = switch (name + desc) {
            case "SDL_ShowSimpleMessageBox(ILjava/lang/CharSequence;Ljava/lang/CharSequence;J)Z",
                 "SDL_ShowSimpleMessageBox(ILjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;J)Z" ->
                code -> code.aload(1).aload(2);
            case "SDL_ShowMessageBox(Lorg/lwjgl/sdl/SDL_MessageBoxData;Ljava/nio/IntBuffer;)Z" -> code -> {
                ClassDesc data = ClassDesc.ofInternalName("org/lwjgl/sdl/SDL_MessageBoxData");
                MethodTypeDesc string = MethodTypeDesc.ofDescriptor("()Ljava/lang/String;");
                code.aload(0).invokevirtual(data, "titleString", string)
                    .aload(0).invokevirtual(data, "messageString", string);
            };
            // Raw pointers: only the forms above call them, and those no longer do.
            case "nSDL_ShowSimpleMessageBox(IJJJ)Z", "nSDL_ShowMessageBox(JJ)Z" ->
                code -> code.ldc("raw pointers").ldc("text not read");
            default -> null;
        };
        if (load == null) {
            return null;
        }
        boolean buffers = desc.startsWith("(ILjava/nio/ByteBuffer;");
        return code -> {
            load.accept(code);
            code.invokestatic(bridge, "suppressHeadlessMessageBox", buffers ? utf8 : text).ireturn();
        };
    }

    /** Lightweight {@link ClassFileTransformer} applying {@link #patchHeadlessGlfw(byte[])} to {@code org/lwjgl/glfw/GLFW}. */
    public static final class HeadlessGlfwTransformer implements ClassFileTransformer {
        private final HostDiagRing diag;

        /** Creates a headless GLFW transformer that records errors to {@code diag} when non-null. */
        public HeadlessGlfwTransformer(HostDiagRing diag) {
            this.diag = diag;
        }

        @Override
        public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer
        ) {
            if (!GLFW_INTERNAL_NAME.equals(className) || classfileBuffer == null) {
                return null;
            }
            try {
                return patchHeadlessGlfw(classfileBuffer);
            } catch (Throwable t) {
                if (diag != null) {
                    diag.error("TRANSFORM_ERROR", "Failed transforming " + className + ": " + t);
                }
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }
    }

    /**
     * Patches Minecraft's {@code KeyMapping} ({@code 1.21.1} / {@code 26.1.2}) or
     * {@code KeyBinding} ({@code 1.7.10}) classfile bytes so {@code resetMapping()} /
     * {@code resetKeyBindingArrayAndHash()} restores vanilla lookup entries at its tail and
     * {@code same(KeyMapping)} vetoes disjoint-context / mismatched-modifier Marrow comparisons.
     *
     * @return patched classfile bytes, or {@code null} when no target method matched or input is {@code null}
     */
    private HostCoreAgent() {}

    /** Standard JVM {@code -javaagent} startup entrypoint. */
    public static void premain(String args, Instrumentation inst) {
        PREMAIN_NS.compareAndSet(0L, System.nanoTime());
        try {
            Objects.requireNonNull(inst, "instrumentation");
            Path gameDir = resolveGameDir(parseAgentArgs(args));
            Path agentJar = locateAgentJar();
            ensureBridgeOnBootstrap(inst, agentJar, gameDir);
            Class<?> bootCls = Class.forName(BOOT_CLASS_NAME);
            bootCls.getMethod("install", Instrumentation.class, String.class, Path.class, Path.class)
                .invoke(null, inst, args, agentJar, gameDir);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("[Marrow] HostCoreAgent.premain failed: " + cause);
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("HostCoreAgent.premain failed", cause);
        } catch (Throwable t) {
            System.err.println("[Marrow] HostCoreAgent.premain failed: " + t);
            if (t instanceof Error) {
                throw (Error) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            throw new IllegalStateException("HostCoreAgent.premain failed", t);
        }
    }

    /** Dynamic JVM attach entrypoint. */
    public static void agentmain(String args, Instrumentation inst) {
        premain(args, inst);
    }

    /** CLI entrypoint supporting {@code --self-test} to verify hostcore initialization and print JSON status. */
    public static void main(String[] args) {
        boolean selfTest = false;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if ("--self-test".equals(args[i])) {
                    selfTest = true;
                } else {
                    System.err.println("[Marrow] Unknown argument: " + args[i] + " (expected --self-test)");
                    System.exit(2);
                }
            }
        }
        if (!selfTest) {
            System.err.println("Usage: java -jar marrow-agent-core.jar --self-test");
            System.exit(2);
        }
        try {
            Class<?> bootCls = Class.forName(BOOT_CLASS_NAME);
            String json = (String) bootCls.getMethod("runSelfTest").invoke(null);
            System.out.println(json);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("[Marrow] self-test failed: " + cause);
            System.exit(1);
        } catch (Throwable t) {
            System.err.println("[Marrow] self-test failed: " + t);
            System.exit(1);
        }
    }

    private static void ensureBridgeOnBootstrap(Instrumentation inst, Path agentJar, Path gameDir) throws IOException {
        try {
            Class.forName(BRIDGE_CLASS_NAME, false, null);
            return;
        } catch (ClassNotFoundException notYetLoaded) {
            System.err.println("[Marrow] Appending " + BRIDGE_JAR_NAME + " to bootstrap classloader search");
        }
        Path bridgeJar = resolveBridgeJar(agentJar, gameDir);
        if (bridgeJar == null) {
            throw new IllegalStateException(
                BRIDGE_JAR_NAME + " not found beside agent JAR or at " + EMBEDDED_BRIDGE_RESOURCE
            );
        }
        // Per Instrumentation.appendToBootstrapClassLoaderSearch, leave JarFile open for the JVM.
        inst.appendToBootstrapClassLoaderSearch(new JarFile(bridgeJar.toFile()));
    }

    static Path locateAgentJar() {
        try {
            CodeSource cs = HostCoreAgent.class.getProtectionDomain().getCodeSource();
            if (cs == null || cs.getLocation() == null) {
                return null;
            }
            return Paths.get(cs.getLocation().toURI());
        } catch (Throwable t) {
            System.err.println("[Marrow] Could not resolve agent JAR location: " + t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return null;
        }
    }

    static Path resolveBridgeJar(Path agentJar, Path gameDir) throws IOException {
        if (agentJar != null && agentJar.getParent() != null) {
            Path sibling = agentJar.getParent().resolve(BRIDGE_JAR_NAME);
            if (Files.isRegularFile(sibling)) {
                return sibling;
            }
        }
        try (InputStream in = HostCoreAgent.class.getResourceAsStream(EMBEDDED_BRIDGE_RESOURCE)) {
            if (in == null) {
                return null;
            }
            Path dir = gameDir.resolve(".marrow");
            Files.createDirectories(dir);
            Path dst = dir.resolve(BRIDGE_JAR_NAME);
            Path tmp = Files.createTempFile(dir, ".bridge-", ".jar.tmp");
            boolean moved = false;
            try {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException atomicUnsupported) {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
                return dst;
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException cleanupErr) {
                        System.err.println("[Marrow] Failed cleaning up temp bridge JAR: " + cleanupErr);
                    }
                }
            }
        }
    }

    static Path resolveSafePath(String raw, String optionName) {
        if (raw == null) {
            throw new IllegalArgumentException(optionName + " path must not be null");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(optionName + " path must not be empty");
        }
        if (trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(optionName + " path contains NUL character");
        }
        int start = 0;
        int len = trimmed.length();
        for (int i = 0; i <= len; i++) {
            if (i == len || trimmed.charAt(i) == '/' || trimmed.charAt(i) == '\\') {
                if (i - start == 2 && trimmed.charAt(start) == '.' && trimmed.charAt(start + 1) == '.') {
                    throw new IllegalArgumentException(optionName + " path must not contain '..' traversal: " + trimmed);
                }
                start = i + 1;
            }
        }
        try {
            Path parsed = Paths.get(trimmed);
            for (Path part : parsed) {
                if ("..".equals(part.toString())) {
                    throw new IllegalArgumentException(optionName + " path must not contain '..' traversal: " + trimmed);
                }
            }
            return parsed.toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid " + optionName + " path '" + trimmed + "': " + e.getMessage(), e);
        }
    }

    static String validateClotPaths(String clotProp) {
        if (clotProp == null || clotProp.trim().isEmpty()) {
            return clotProp;
        }
        String sep = File.pathSeparator;
        int len = clotProp.length();
        for (int i = 0, j; i <= len; i = j + sep.length()) {
            j = clotProp.indexOf(sep, i);
            if (j < 0) {
                j = len;
            }
            String seg = clotProp.substring(i, j).trim();
            if (!seg.isEmpty()) {
                resolveSafePath(seg, "marrow.clot");
            }
        }
        return clotProp;
    }

    private static Path resolveGameDir(Map<String, String> parsedArgs) {
        String raw = option("marrow.gamedir", parsedArgs, "gamedir");
        if (raw == null || raw.isEmpty()) {
            raw = System.getProperty("user.dir", ".");
            return Paths.get(raw).toAbsolutePath().normalize();
        }
        return resolveSafePath(raw, "marrow.gamedir");
    }

    static Map<String, String> parseAgentArgs(String args) {
        if (args == null || args.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new HashMap<String, String>();
        String[] parts = args.split(",");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            if (eq > 0 && eq < part.length() - 1) {
                out.put(part.substring(0, eq).trim().toLowerCase(Locale.ROOT), part.substring(eq + 1).trim());
            } else {
                out.put(part.toLowerCase(Locale.ROOT), "true");
            }
        }
        return out;
    }

    static String option(String propName, Map<String, String> parsedArgs, String argKey) {
        String prop = System.getProperty(propName);
        if (prop != null && !prop.trim().isEmpty()) {
            return prop.trim();
        }
        if (parsedArgs != null && argKey != null) {
            String v = parsedArgs.get(argKey);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    static boolean boolOption(String propName, Map<String, String> parsedArgs, String argKey) {
        String raw = option(propName, parsedArgs, argKey);
        return "true".equalsIgnoreCase(raw) || "1".equals(raw);
    }

    /**
     * Parses a Minecraft version string ({@code "1.7.10"}, {@code "1.21.1"}, {@code "26.1.2"},
     * generic {@code major.minor.patch}, or packed integer code) into its packed {@code HostAbi.MC_*} integer.
     */
    public static int parseMcVersion(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return HostAbi.MC_26_4_1;
        }
        String s = raw.trim();
        if ("1.7.10".equals(s)) {
            return HostAbi.MC_1_7_10;
        }
        if ("1.21.1".equals(s)) {
            return HostAbi.MC_1_21_1;
        }
        if ("26.1.2".equals(s)) {
            return HostAbi.MC_26_1_2;
        }
        if ("26.4.1".equals(s)) {
            return HostAbi.MC_26_4_1;
        }
        String[] dots = s.split("\\.");
        if (dots.length == 2 || dots.length == 3) {
            try {
                int major = Integer.parseInt(dots[0]);
                int minor = Integer.parseInt(dots[1]);
                int patch = dots.length == 3 ? Integer.parseInt(dots[2]) : 0;
                if (major >= 0 && major <= 200000 && minor >= 0 && minor < 100 && patch >= 0 && patch < 100) {
                    return major * 10000 + minor * 100 + patch;
                }
            } catch (NumberFormatException ignoredForFallback) {
                throw new IllegalArgumentException("Invalid Minecraft version string: " + raw, ignoredForFallback);
            }
        }
        try {
            int code = Integer.parseInt(s);
            if (code > 0) {
                return code;
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid Minecraft version string: " + raw, e);
        }
        throw new IllegalArgumentException("Invalid Minecraft version string: " + raw);
    }

    /** Formats a packed version code the way {@link #parseMcVersion} reads it ({@code 260102} is {@code "26.1.2"}). */
    static String formatMcVersion(int mcCode) {
        String majorMinor = (mcCode / 10000) + "." + (mcCode / 100 % 100);
        int patch = mcCode % 100;
        return patch == 0 ? majorMinor : majorMinor + "." + patch;
    }

    static String nativeLibraryFileName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "marrow.dll";
        }
        if (os.contains("mac")) {
            return "libmarrow.dylib";
        }
        return "libmarrow.so";
    }

    static Path findNativeLibrary(String explicitProp, Path agentDir, Path gameDir) {
        if (explicitProp != null && !explicitProp.trim().isEmpty()) {
            Path p = resolveSafePath(explicitProp, "marrow.dll");
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("Explicit -Dmarrow.dll not found: " + p);
            }
            return p;
        }
        String name = nativeLibraryFileName();
        Path[] candidates = {
            agentDir != null ? agentDir.resolve(name) : null,
            gameDir.resolve(".marrow").resolve(name),
            gameDir.resolve(name)
        };
        for (int i = 0; i < candidates.length; i++) {
            Path c = candidates[i];
            if (c != null && Files.isRegularFile(c)) {
                return c.toAbsolutePath();
            }
        }
        return null;
    }

    static boolean isExcludedClass(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return true;
        }
        for (int i = 0; i < EXCLUDED_PREFIXES.length; i++) {
            if (internalName.startsWith(EXCLUDED_PREFIXES[i])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lightweight {@link ClassFileTransformer} applying headless SDL3 and GLFW hooks
     * via JDK 25 {@link java.lang.classfile} and {@link ClassFileHooker}.
     */
    public static final class CoreClassTransformer implements ClassFileTransformer {
        private final boolean headless;
        private final boolean dedicatedServer;
        private final HostDiagRing diag;
        private final AtomicLong transformedCount = new AtomicLong();
        private final AtomicLong skippedCount = new AtomicLong();
        private final AtomicLong errorCount = new AtomicLong();
        private final AtomicBoolean windowingPatched = new AtomicBoolean();
        private final AtomicBoolean mousePatched = new AtomicBoolean();
        private final AtomicReference<String> headlessPatchFailure = new AtomicReference<>();

        public CoreClassTransformer(boolean headless, boolean dedicatedServer, HostDiagRing diag) {
            this.headless = headless;
            this.dedicatedServer = dedicatedServer;
            this.diag = Objects.requireNonNull(diag, "diag");
        }

        public boolean isHeadless() { return headless; }
        public boolean isDedicatedServer() { return dedicatedServer; }
        public long transformedCount() { return transformedCount.get(); }
        public long skippedCount() { return skippedCount.get(); }
        public long errorCount() { return errorCount.get(); }

        /** Returns {@code true} once {@code SDLVideo} or {@code GLFW} has been patched for headless mode. */
        public boolean isWindowingPatched() { return windowingPatched.get(); }

        /** Returns {@code true} once {@code SDLMouse} has been patched for headless mode. */
        public boolean isMousePatched() { return mousePatched.get(); }

        /** Returns the first recorded headless SDL3 patch failure message, or {@code null} if none occurred. */
        public String headlessPatchFailure() { return headlessPatchFailure.get(); }

        /**
         * Fails closed with {@link IllegalStateException} when {@code headless && !dedicatedServer}
         * and either a headless SDL3 patch failed or no windowing class ({@code SDLVideo} or
         * {@code GLFW}) was patched. No-op on dedicated servers and non-headless runs.
         */
        public void requireHeadlessWindowingPatched() {
            if (!headless || dedicatedServer) {
                return;
            }
            String failure = headlessPatchFailure.get();
            if (failure != null) {
                throw new IllegalStateException(
                    "[Marrow] Headless client startup aborted because headless patching failed: " + failure);
            }
            if (!windowingPatched.get()) {
                throw new IllegalStateException(
                    "[Marrow] Headless client startup aborted because no windowing class ("
                        + SDL_VIDEO_INTERNAL_NAME + " or " + GLFW_INTERNAL_NAME
                        + ") was patched; refusing to open a visible window.");
            }
        }

        /**
         * Fails closed with {@link IllegalStateException} when {@code headless && !dedicatedServer}
         * and either a headless SDL3 patch failed or {@code SDLMouse} has not been patched yet.
         * No-op on dedicated servers and non-headless runs.
         */
        public void requireHeadlessMousePatched() {
            if (!headless || dedicatedServer) {
                return;
            }
            String failure = headlessPatchFailure.get();
            if (failure != null) {
                throw new IllegalStateException(
                    "[Marrow] Headless simulated focus refused because headless patching failed: " + failure);
            }
            if (!mousePatched.get()) {
                throw new IllegalStateException(
                    "[Marrow] Headless simulated focus refused because " + SDL_MOUSE_INTERNAL_NAME
                        + " was not patched; refusing to risk grabbing or warping the desktop mouse.");
            }
        }

        public boolean mayTransformClass(String internalName) {
            return !isExcludedClass(internalName) && headless && isHeadlessTargetClass(internalName);
        }

        @Override
        public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer
        ) {
            if (className == null || classfileBuffer == null || isExcludedClass(className) || !headless) {
                return null;
            }
            if (isHeadlessSdlClass(className)) {
                byte[] patched;
                try {
                    patched = switch (className) {
                        case SDL_VIDEO_INTERNAL_NAME -> patchHeadlessSdlVideo(classfileBuffer, loader);
                        case SDL_MOUSE_INTERNAL_NAME -> patchHeadlessSdlMouse(classfileBuffer, loader);
                        case SDL_CLIPBOARD_INTERNAL_NAME -> patchHeadlessSdlClipboard(classfileBuffer, loader);
                        case SDL_MISC_INTERNAL_NAME -> patchHeadlessSdlMisc(classfileBuffer, loader);
                        case SDL_MESSAGE_BOX_INTERNAL_NAME -> patchHeadlessSdlMessageBox(classfileBuffer, loader);
                        default -> null;
                    };
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vme) {
                        errorCount.incrementAndGet();
                        headlessPatchFailure.compareAndSet(null, className + ": " + vme);
                        throw vme;
                    }
                    throw failHeadlessSdlPatch(className, t.toString(), t);
                }
                if (patched == null) {
                    throw failHeadlessSdlPatch(
                        className, "required SDL3 methods did not match; refusing unpatched headless load", null);
                }
                if (SDL_VIDEO_INTERNAL_NAME.equals(className)) {
                    windowingPatched.set(true);
                } else if (SDL_MOUSE_INTERNAL_NAME.equals(className)) {
                    mousePatched.set(true);
                }
                transformedCount.incrementAndGet();
                return patched;
            }
            if (GLFW_INTERNAL_NAME.equals(className)) {
                try {
                    byte[] patched = patchHeadlessGlfw(classfileBuffer);
                    if (patched == null) {
                        skippedCount.incrementAndGet();
                        return null;
                    }
                    windowingPatched.set(true);
                    transformedCount.incrementAndGet();
                    return patched;
                } catch (Throwable t) {
                    errorCount.incrementAndGet();
                    diag.error("TRANSFORM_ERROR", "Failed transforming " + className + ": " + t);
                    if (t instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    return null;
                }
            }
            return null;
        }

        private IllegalStateException failHeadlessSdlPatch(String className, String detail, Throwable cause) {
            errorCount.incrementAndGet();
            String msg = "Failed patching " + className + " for headless mode: " + detail;
            // Record the failure because JVM TransformerManager swallows exceptions thrown from transform().
            headlessPatchFailure.compareAndSet(null, msg);
            diag.error("HEADLESS_PATCH_FAIL", msg);
            System.err.println("[Marrow] " + msg);
            return cause != null
                ? new IllegalStateException("[Marrow] " + msg, cause)
                : new IllegalStateException("[Marrow] " + msg);
        }
    }
    /**
     * Post-bootstrap agent installer. Only loaded via reflection after {@code marrow-bridge-core.jar}
     * has been appended to the bootstrap classloader search path.
     */
    public static final class Boot {
        private static volatile HostCoreRuntime activeRuntime;
        private static volatile CoreClassTransformer activeTransformer;
        private static volatile ClassFileTransformer activeAdapterTransformer;
        private static volatile ClassFileTransformer activeDefaultAttributesTransformer;
        private static volatile ClassFileTransformer activeBundleTransformer;
        private static volatile com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper activeDefaultAttributesWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper activePreviousDefaultAttributesWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper activeCustomPayloadCodecMapWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper activePreviousCustomPayloadCodecMapWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.KeybindHook activeKeybindHook;
        private static volatile com.marrow.bridge.MarrowBridge.KeybindHook activePreviousKeybindHook;
        private static volatile Object activeAdapter;
        private static volatile Runnable activeShutdownTask;
        private static volatile Thread activeShutdownHook;
        private static volatile Instrumentation activeInstrumentation;

        private Boot() {}

        /** Returns the installed runtime, or {@code null} if {@link #install} has not run. */
        public static HostCoreRuntime activeRuntime() {
            return activeRuntime;
        }

        /** Returns the installed classfile transformer, or {@code null} if {@link #install} has not run. */
        public static CoreClassTransformer activeTransformer() {
            return activeTransformer;
        }

        /**
         * Verifies that headless windowing was patched before a client window is created or shown.
         * No-op when {@code !headless || dedicatedServer}.
         */
        public static void requireHeadlessWindowingPatched(boolean headless, boolean dedicatedServer) {
            if (!headless || dedicatedServer) {
                return;
            }
            CoreClassTransformer tx = activeTransformer;
            if (tx == null) {
                throw new IllegalStateException(
                    "[Marrow] Headless client startup aborted because CoreClassTransformer is not installed; "
                        + "refusing to open a visible window.");
            }
            tx.requireHeadlessWindowingPatched();
        }

        /**
         * Verifies that headless {@code SDLMouse} was patched before enabling simulated window focus
         * (which permits vanilla {@code MouseHandler.grabMouse()}). No-op when {@code !headless || dedicatedServer}.
         */
        public static void requireHeadlessMousePatched(boolean headless, boolean dedicatedServer) {
            if (!headless || dedicatedServer) {
                return;
            }
            CoreClassTransformer tx = activeTransformer;
            if (tx == null) {
                throw new IllegalStateException(
                    "[Marrow] Headless simulated focus refused because CoreClassTransformer is not installed; "
                        + "refusing to risk grabbing or warping the desktop mouse.");
            }
            tx.requireHeadlessMousePatched();
        }

        static void retransformLoadedHeadlessClasses(
            Instrumentation inst,
            CoreClassTransformer transformer,
            boolean canRetransform,
            HostDiagRing diag
        ) {
            Class<?>[] loaded = inst.getAllLoadedClasses();
            if (loaded == null || loaded.length == 0) {
                return;
            }
            List<Class<?>> targets = null;
            for (Class<?> cls : loaded) {
                if (cls == null) {
                    continue;
                }
                String internalName = cls.getName().replace('.', '/');
                if (transformer.mayTransformClass(internalName)) {
                    if (targets == null) {
                        targets = new ArrayList<>();
                    }
                    targets.add(cls);
                }
            }
            if (targets == null) {
                return;
            }
            if (!canRetransform) {
                throw new IllegalStateException(
                    "[Marrow] Headless target class(es) were already loaded before CoreClassTransformer "
                        + "registered and retransformation is not supported: " + targets);
            }
            for (Class<?> cls : targets) {
                if (!inst.isModifiableClass(cls)) {
                    throw new IllegalStateException(
                        "[Marrow] Headless target class was already loaded and is not modifiable: " + cls.getName());
                }
            }
            try {
                inst.retransformClasses(targets.toArray(new Class<?>[0]));
            } catch (UnmodifiableClassException e) {
                throw new IllegalStateException(
                    "[Marrow] Failed to retransform already-loaded headless target class(es): " + targets, e);
            }
            String failure = transformer.headlessPatchFailure();
            if (failure != null) {
                throw new IllegalStateException(
                    "[Marrow] Failed to retransform already-loaded headless target class(es): " + failure);
            }
            if (diag != null) {
                diag.info("HEADLESS_RETRANSFORM", "Retransformed already-loaded headless classes: " + targets.size());
            }
        }

        /** Returns the version-specific adapter transformer, or {@code null} when none is active. */
        public static ClassFileTransformer activeAdapterTransformer() {
            return activeAdapterTransformer;
        }

        /** Returns the eager {@code DefaultAttributes} transformer, or {@code null} when none is active. */
        public static ClassFileTransformer activeDefaultAttributesTransformer() {
            return activeDefaultAttributesTransformer;
        }

        /** Returns the active version-specific Minecraft adapter, or {@code null} when using the base bridge adapter. */
        public static Object activeAdapter() {
            return activeAdapter;
        }

        /** Installs {@link HostCoreRuntime}, wires {@code MarrowBridge}, and registers {@link CoreClassTransformer}. */
        public static synchronized HostCoreRuntime install(
            Instrumentation inst, String args, Path agentJar, Path gameDir
        ) throws IOException {
            return install(inst, args, agentJar, gameDir, NativeBackend.create());
        }

        static synchronized HostCoreRuntime install(
            Instrumentation inst, String args, Path agentJar, Path gameDir, NativeBackend backend
        ) throws IOException {
            Objects.requireNonNull(backend, "backend");
            long premainNs = premainNanoTime();
            Map<String, String> parsedArgs = parseAgentArgs(args);
            int mcVersion = parseMcVersion(option("marrow.mc", parsedArgs, "mc"));
            boolean headless = boolOption("marrow.headless", parsedArgs, "headless");
            boolean agent = boolOption("marrow.agent", parsedArgs, "agent");
            boolean server = boolOption("marrow.server", parsedArgs, "server");

            HostCoreRuntime runtime = new HostCoreRuntime(backend, gameDir, mcVersion, headless, agent, server);
            boolean installed = false;
            ClassFileTransformer registeredAdapterTx = null;
            CoreClassTransformer registeredCoreTx = null;
            ClassFileTransformer registeredDefaultAttrsTx = null;
            ClassFileTransformer registeredBundleTx = null;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper installedDefaultAttrsWrapper = null;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper previousDefaultAttrsWrapper = null;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper installedCodecMapWrapper = null;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper previousCodecMapWrapper = null;
            com.marrow.bridge.MarrowBridge.KeybindHook installedKeybindHook = null;
            com.marrow.bridge.MarrowBridge.KeybindHook previousKeybindHook = null;
            Runnable adapterCleanup = null;
            try {
            String strictProp = option("marrow.abi.strict", parsedArgs, "abi_strict");
            boolean strictAbi = strictProp == null
                || (!"false".equalsIgnoreCase(strictProp) && !"0".equals(strictProp));
            runtime.setStrictSchemaHash(strictAbi);

            Path agentDir = agentJar != null ? agentJar.getParent() : null;
            String dllProp = option("marrow.dll", parsedArgs, "dll");
            Path dll = findNativeLibrary(dllProp, agentDir, gameDir);
            if (dll != null) {
                if (!backend.bind(dll.toString())) {
                    String msg = "Failed to bind native library: " + dll + " via " + backend.backendName();
                    runtime.diagnostics().error("NATIVE_BIND_FAIL", msg);
                    throw new IllegalStateException(msg);
                }
                runtime.setNativeLibraryPath(dll);
                runtime.verifyNativeAbi();
                runtime.forwardSystemProperties();
            } else {
                runtime.diagnostics().info(
                    "NATIVE_LIB_ABSENT",
                    "Native library " + nativeLibraryFileName() + " not found; running in Java-only mode"
                );
                runtime.forwardSystemProperties();
            }

            String clotProp = validateClotPaths(option("marrow.clot", parsedArgs, "clot"));
            runtime.mountClots(clotProp);

            runtime.ensureContentLoaded();

            final HostCoreRuntime rtRef = runtime;
            CoreClassTransformer transformer = new CoreClassTransformer(headless, server, runtime.diagnostics());

            ClassFileTransformer adapterTransformer = null;
            Object adapter = null;

            if (mcVersion == HostAbi.MC_26_4_1) {
                final boolean ded = server;
                final boolean agent264 = agent;
                final boolean headless264 = headless;
                final HostDiagRing diag264 = runtime.diagnostics();
                final Map<ClassLoader, ClassHierarchyResolver> resolverCache264 =
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
                final ClassFileTransformer tx264 = new ClassFileTransformer() {
                    @Override
                    public byte[] transform(
                        ClassLoader loader,
                        String className,
                        Class<?> classBeingRedefined,
                        java.security.ProtectionDomain pd,
                        byte[] classfileBuffer
                    ) {
                        if (className == null || classfileBuffer == null
                            || className.startsWith("com/marrow/")
                            || className.startsWith("java/")
                            || className.startsWith("jdk/")
                            || className.startsWith("sun/")) {
                            return null;
                        }
                        boolean hitCore = Mc264Hooks.isTargetClass(className, ded, agent264, headless264);
                        boolean hitAccel = Mc264RenderAccelHooks.isTargetClass(className, ded);
                        boolean hitTerrain = Mc264TerrainHooks.isTargetClass(className, ded);
                        boolean hitScene = Mc264SceneHooks.isTargetClass(className, ded);
                        if (!hitCore && !hitAccel && !hitTerrain && !hitScene) {
                            return null;
                        }
                        try {
                            ClassHierarchyResolver resolver = resolverCache264.computeIfAbsent(
                                loader, cl -> ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(cl)));
                            byte[] cur = classfileBuffer;
                            boolean changed = false;
                            if (hitCore) {
                                byte[] p = Mc264Hooks.patchClass(className, cur, ded, agent264, headless264, resolver);
                                if (p != null) {
                                    cur = p;
                                    changed = true;
                                }
                            }
                            if (hitAccel) {
                                byte[] p = Mc264RenderAccelHooks.patchClass(className, cur, ded, resolver);
                                if (p != null) {
                                    cur = p;
                                    changed = true;
                                }
                            }
                            if (hitTerrain) {
                                byte[] p = Mc264TerrainHooks.patchClass(className, cur, ded, resolver);
                                if (p != null) {
                                    cur = p;
                                    changed = true;
                                }
                            }
                            if (hitScene) {
                                byte[] p = Mc264SceneHooks.patchClass(className, cur, ded, resolver);
                                if (p != null) {
                                    cur = p;
                                    changed = true;
                                }
                            }
                            return changed ? cur : null;
                        } catch (Throwable t) {
                            diag264.error("MC264_TRANSFORM_ERROR", "Failed transforming " + className + ": " + t);
                            if (t instanceof VirtualMachineError vme) {
                                throw vme;
                            }
                            return null;
                        }
                    }
                };
                // 1. Eagerly initialize Mc264Hooks, Mc264RenderAccelHooks, and ClassFileHooker (none references net.minecraft.*)
                //    BEFORE registering tx264 to prevent re-entrant LinkageError inside transform().
                int targetCount264 = Mc264Hooks.targetClasses(ded, agent264, headless264).size()
                    + Mc264RenderAccelHooks.targetClasses(ded).size()
                    + Mc264TerrainHooks.targetClasses(ded).size()
                    + Mc264SceneHooks.targetClasses(ded).size();
                Mc264RenderAccelHooks.setClotPaths(clotProp);
                resolverCache264.put(
                    HostCoreAgent.class.getClassLoader(),
                    ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(HostCoreAgent.class.getClassLoader())));
                // 2. Register transformers BEFORE loading Mc264Adapter so JVM verification of Mc264Adapter
                //    cannot load any net.minecraft.* target class (e.g. ClientboundCustomPayloadPacket) unpatched.
                adapterTransformer = tx264;
                inst.addTransformer(tx264, false);
                registeredAdapterTx = tx264;
                boolean canRetransform = headless && !server && inst.isRetransformClassesSupported();
                inst.addTransformer(transformer, canRetransform);
                registeredCoreTx = transformer;
                if (headless && !server) {
                    retransformLoadedHeadlessClasses(inst, transformer, canRetransform, diag264);
                }
                String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
                String metalProp = System.getProperty("marrow.metal");
                String metalDylibProp = System.getProperty("marrow.metal.dylib");
                boolean hasExplicitMetalDylib = metalDylibProp != null && !metalDylibProp.isBlank();
                boolean wantMetal = false;
                if (!ded && osName.contains("mac") && !"false".equalsIgnoreCase(metalProp)) {
                    Path siblingMetal = null;
                    if (!hasExplicitMetalDylib) {
                        Path dllDir = dll != null ? dll.getParent() : null;
                        if (dllDir != null && Files.isRegularFile(dllDir.resolve("libmarrow_metal.dylib"))) {
                            siblingMetal = dllDir.resolve("libmarrow_metal.dylib").toAbsolutePath();
                        } else if (agentDir != null && Files.isRegularFile(agentDir.resolve("libmarrow_metal.dylib"))) {
                            siblingMetal = agentDir.resolve("libmarrow_metal.dylib").toAbsolutePath();
                        }
                        if (siblingMetal != null) {
                            System.setProperty("marrow.metal.dylib", siblingMetal.toString());
                        }
                    }
                    wantMetal = "true".equalsIgnoreCase(metalProp) || hasExplicitMetalDylib || siblingMetal != null;
                }
                if (wantMetal) {
                    try {
                        Class<?> mba = Class.forName("com.marrow.mc264.metal.MetalBackendAgent");
                        String mode = "true".equalsIgnoreCase(metalProp) ? "force" : "auto";
                        mba.getMethod("premain", String.class, Instrumentation.class).invoke(null, mode, inst);
                        diag264.info("MC264_METAL_READY", "Registered native MetalBackendAgent (mode=" + mode + ", no fallback)");
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Failed to register MetalBackendAgent on macOS", e);
                    }
                }
                if (ded) {
                    registeredBundleTx = ServerBundle.open(inst, diag264);
                    if (registeredBundleTx != null) {
                        diag264.info("SERVER_BUNDLE", "Opened the bundled server jar for the 26.4.1 adapter");
                    }
                }
                // 3. Now load and install Mc264Adapter.
                Object ad264 = null;
                try {
                    Class<?> adCls = Class.forName(
                        "com.marrow.mc264.Mc264Adapter", true, HostCoreAgent.class.getClassLoader());
                    HostAdapter installedAd = (HostAdapter) adCls.getConstructor(HostCoreRuntime.class).newInstance(runtime);
                    installedAd.install();
                    ad264 = installedAd;
                    adapterCleanup = () -> {
                        try {
                            installedAd.uninstall();
                        } catch (Throwable t) {
                            if (t instanceof VirtualMachineError vme) {
                                throw vme;
                            }
                            diag264.warn("MC264_UNINSTALL_FAIL", "Mc264Adapter.uninstall failed: " + t);
                        }
                    };
                } catch (ClassNotFoundException e) {
                    throw new IllegalStateException(
                        "Minecraft 26.4.1 requires com.marrow.mc264.Mc264Adapter (rebuild host with MARROW_MC264_CP set)", e);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Failed to initialize Mc264Adapter", e);
                }
                adapter = ad264;
                diag264.info(
                    "MC264_PLAN_READY",
                    "Registered 26.4.1 ClassFileHooker plan: classes="
                        + targetCount264 + " server=" + ded
                );
            } else {
                boolean canRetransform = headless && !server && inst.isRetransformClassesSupported();
                inst.addTransformer(transformer, canRetransform);
                registeredCoreTx = transformer;
                if (headless && !server) {
                    retransformLoadedHeadlessClasses(inst, transformer, canRetransform, runtime.diagnostics());
                }
                runtime.installIntoBridge();
            }

            if (server) {
                runtime.ensureServerInitialized();
            }

            final Runnable cleanupRef = adapterCleanup;
            final AtomicBoolean cleaned = new AtomicBoolean();
            final Runnable shutdownTask = new Runnable() {
                @Override
                public void run() {
                    if (!cleaned.compareAndSet(false, true)) {
                        return;
                    }
                    if (cleanupRef != null) {
                        try {
                            cleanupRef.run();
                        } catch (Throwable t) {
                            System.err.println("[Marrow] Adapter shutdown cleanup failed: " + t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        }
                    }
                    try {
                        rtRef.shutdown();
                    } catch (Throwable t) {
                        System.err.println("[Marrow] Shutdown hook failed: " + t);
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                    }
                }
            };

            activeRuntime = runtime;
            activeTransformer = transformer;
            activeAdapterTransformer = adapterTransformer;
            activeDefaultAttributesTransformer = registeredDefaultAttrsTx;
            activeBundleTransformer = registeredBundleTx;
            activeDefaultAttributesWrapper = installedDefaultAttrsWrapper;
            activePreviousDefaultAttributesWrapper = previousDefaultAttrsWrapper;
            activeCustomPayloadCodecMapWrapper = installedCodecMapWrapper;
            activePreviousCustomPayloadCodecMapWrapper = previousCodecMapWrapper;
            activeKeybindHook = installedKeybindHook;
            activePreviousKeybindHook = previousKeybindHook;
            activeAdapter = adapter;
            activeShutdownTask = shutdownTask;
            activeInstrumentation = inst;

            Thread shutdownHook = new Thread(new Runnable() {
                @Override
                public void run() {
                    shutdownTask.run();
                    clearActiveIfMatching(rtRef);
                }
            }, "marrow-hostcore-shutdown");
            try {
                Runtime.getRuntime().addShutdownHook(shutdownHook);
                activeShutdownHook = shutdownHook;
            } catch (IllegalStateException shutdownInProgress) {
                activeShutdownHook = null;
                System.err.println("[Marrow] JVM shutdown in progress; skipped registering hook: " + shutdownInProgress);
            }

            installed = true;
            return runtime;
            } finally {
                if (!installed) {
                    clearActiveIfMatching(runtime);
                    removeTransformerSafely(inst, registeredAdapterTx);
                    removeTransformerSafely(inst, registeredCoreTx);
                    removeTransformerSafely(inst, registeredDefaultAttrsTx);
                    removeTransformerSafely(inst, registeredBundleTx);
                    restoreDefaultAttributesWrapperIfOwned(
                        installedDefaultAttrsWrapper, previousDefaultAttrsWrapper
                    );
                    restoreCustomPayloadCodecMapWrapperIfOwned(
                        installedCodecMapWrapper, previousCodecMapWrapper
                    );
                    restoreKeybindHookIfOwned(installedKeybindHook, previousKeybindHook);
                    if (adapterCleanup != null) {
                        try {
                            adapterCleanup.run();
                        } catch (Throwable t) {
                            System.err.println("[Marrow] Adapter cleanup after failed install threw: " + t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        }
                    }
                    try {
                        runtime.shutdown();
                    } catch (Throwable t) {
                        System.err.println("[Marrow] Runtime shutdown after failed install threw: " + t);
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                    }
                }
            }
        }

        private static void restoreDefaultAttributesWrapperIfOwned(
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper installed,
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper previous
        ) {
            if (installed != null
                    && installed != previous
                    && com.marrow.bridge.MarrowBridge.defaultAttributesWrapper == installed) {
                // Defer the wrapper write while any deferred entity registration is in flight.
                com.marrow.bridge.MarrowBridge.setDefaultAttributesWrapper(previous);
            }
        }

        private static void restoreKeybindHookIfOwned(
            com.marrow.bridge.MarrowBridge.KeybindHook installed,
            com.marrow.bridge.MarrowBridge.KeybindHook previous
        ) {
            if (installed != null
                    && installed != previous
                    && com.marrow.bridge.MarrowBridge.keybindHook == installed) {
                com.marrow.bridge.MarrowBridge.setKeybindHook(previous);
            }
        }

        private static void restoreCustomPayloadCodecMapWrapperIfOwned(
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper installed,
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper previous
        ) {
            if (installed != null
                    && installed != previous
                    && com.marrow.bridge.MarrowBridge.customPayloadCodecMapWrapper == installed) {
                com.marrow.bridge.MarrowBridge.setCustomPayloadCodecMapWrapper(previous);
            }
        }

        private static void removeTransformerSafely(Instrumentation inst, ClassFileTransformer tx) {
            if (inst == null || tx == null) {
                return;
            }
            try {
                inst.removeTransformer(tx);
            } catch (Throwable t) {
                System.err.println("[Marrow] Removing transformer after failed install threw: " + t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }

        private static void detachOwnedCallbacks(Object adapter) {
            if (adapter == null) {
                return;
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.dispatcher, adapter)) {
                com.marrow.bridge.MarrowBridge.dispatcher = null;
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.extraDispatcher, adapter)) {
                com.marrow.bridge.MarrowBridge.setExtraDispatcher(null);
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.bridge26, adapter)) {
                com.marrow.bridge.MarrowBridge.setBridge26(null);
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.hooks17, adapter)) {
                com.marrow.bridge.MarrowBridge.hooks17 = null;
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.errorSink, adapter)) {
                com.marrow.bridge.MarrowBridge.errorSink = null;
            }
            com.marrow.bridge.MarrowBridge.ChunkEntityHook21 chunkHook =
                com.marrow.bridge.MarrowBridge.chunkEntityHook21;
            if (isOwnedByAdapter(chunkHook, adapter)) {
                com.marrow.bridge.MarrowBridge.clearChunkEntityHook21If(chunkHook);
            }
        }

        private static Object readStaticField(Class<?> owner, String name) {
            try {
                Field f = owner.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(null);
            } catch (ReflectiveOperationException e) {
                System.err.println("[Marrow] Failed reading " + owner.getSimpleName() + "." + name + ": " + e);
                return null;
            }
        }

        private static boolean isOwnedByAdapter(Object callback, Object adapter) {
            if (callback == null || adapter == null) {
                return false;
            }
            if (callback == adapter) {
                return true;
            }
            Class<?> cbClass = callback.getClass();
            if (cbClass.getEnclosingClass() != adapter.getClass()) {
                return false;
            }
            try {
                Field outer = cbClass.getDeclaredField("this$0");
                outer.setAccessible(true);
                return outer.get(callback) == adapter;
            } catch (ReflectiveOperationException e) {
                System.err.println("[Marrow] Failed inspecting callback owner for " + cbClass.getName() + ": " + e);
                return false;
            }
        }

        private static synchronized void clearActiveIfMatching(HostCoreRuntime target) {
            if (activeRuntime == target) {
                activeRuntime = null;
                activeTransformer = null;
                activeAdapterTransformer = null;
                activeDefaultAttributesTransformer = null;
                activeBundleTransformer = null;
                activeDefaultAttributesWrapper = null;
                activePreviousDefaultAttributesWrapper = null;
                activeCustomPayloadCodecMapWrapper = null;
                activePreviousCustomPayloadCodecMapWrapper = null;
                activeKeybindHook = null;
                activePreviousKeybindHook = null;
                activeAdapter = null;
                activeShutdownTask = null;
                activeShutdownHook = null;
                activeInstrumentation = null;
            }
        }

        /** Shuts down the active runtime, uninstalls the active adapter, and clears static state (idempotent). */
        public static synchronized void shutdown() {
            Runnable task = activeShutdownTask;
            Thread hook = activeShutdownHook;
            Instrumentation inst = activeInstrumentation;
            ClassFileTransformer adapterTx = activeAdapterTransformer;
            CoreClassTransformer coreTx = activeTransformer;
            ClassFileTransformer defaultAttrsTx = activeDefaultAttributesTransformer;
            ClassFileTransformer bundleTx = activeBundleTransformer;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper installedWrapper =
                activeDefaultAttributesWrapper;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper previousWrapper =
                activePreviousDefaultAttributesWrapper;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper installedCodecWrapper =
                activeCustomPayloadCodecMapWrapper;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper previousCodecWrapper =
                activePreviousCustomPayloadCodecMapWrapper;
            com.marrow.bridge.MarrowBridge.KeybindHook installedKbHook = activeKeybindHook;
            com.marrow.bridge.MarrowBridge.KeybindHook previousKbHook = activePreviousKeybindHook;
            activeRuntime = null;
            activeTransformer = null;
            activeAdapterTransformer = null;
            activeDefaultAttributesTransformer = null;
            activeBundleTransformer = null;
            activeDefaultAttributesWrapper = null;
            activePreviousDefaultAttributesWrapper = null;
            activeCustomPayloadCodecMapWrapper = null;
            activePreviousCustomPayloadCodecMapWrapper = null;
            activeKeybindHook = null;
            activePreviousKeybindHook = null;
            activeAdapter = null;
            activeShutdownTask = null;
            activeShutdownHook = null;
            activeInstrumentation = null;
            if (hook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shutdownInProgress) {
                    System.err.println("[Marrow] Shutdown in progress while removing hook: " + shutdownInProgress);
                }
            }
            if (inst != null) {
                if (adapterTx != null) {
                    inst.removeTransformer(adapterTx);
                }
                if (coreTx != null) {
                    inst.removeTransformer(coreTx);
                }
                if (defaultAttrsTx != null) {
                    inst.removeTransformer(defaultAttrsTx);
                }
                if (bundleTx != null) {
                    inst.removeTransformer(bundleTx);
                }
            }
            restoreDefaultAttributesWrapperIfOwned(installedWrapper, previousWrapper);
            restoreCustomPayloadCodecMapWrapperIfOwned(installedCodecWrapper, previousCodecWrapper);
            restoreKeybindHookIfOwned(installedKbHook, previousKbHook);
            if (task != null) {
                task.run();
            }
        }

        /** Executes a fast standalone smoke check without requiring a live JVM agent or native library. */
        public static String runSelfTest() {
            Path gameDir = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath();
            int mcVersion = parseMcVersion(System.getProperty("marrow.mc"));
            NativeBackend backend = NativeBackend.create();
            HostCoreRuntime rt = new HostCoreRuntime(backend, gameDir, mcVersion, true, false, false);
            try {
                // Verify 4096-byte HostFrame header and SPSC ring round-trip.
                if (rt.hostFrame().byteSize() != HostAbi.HOST_FRAME_BYTES) {
                    throw new IllegalStateException("Unexpected HostFrame size: " + rt.hostFrame().byteSize());
                }
                if (rt.hostFrame().getInt(HostAbi.HF_MAGIC) != HostAbi.FRAME_MAGIC) {
                    throw new IllegalStateException("HostFrame magic mismatch");
                }
                byte[] ping = new byte[] { 1, 2, 3, 4 };
                if (!rt.rings().clientEvent.tryPush(ping)) {
                    throw new IllegalStateException("DualSpscRing tryPush failed");
                }
                byte[] pong = rt.rings().clientEvent.tryPop();
                if (!Arrays.equals(ping, pong)) {
                    throw new IllegalStateException("DualSpscRing round-trip mismatch");
                }
                rt.diagnostics().info("SELF_TEST", "HostCoreAgent self-test passed");
                return rt.toStatusJson();
            } finally {
                rt.shutdown();
            }
        }
    }
}