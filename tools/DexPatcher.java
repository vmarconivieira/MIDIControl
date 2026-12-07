import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class DexPatcher {
    private static String methodKey(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(m.getName()).append('(');
        for (CharSequence p : m.getParameterTypes()) {
            sb.append(p);
        }
        sb.append(')').append(m.getReturnType());
        return sb.toString();
    }

    private static Map<String, Method> indexMethods(ClassDef cls) {
        if (cls == null) {
            throw new IllegalStateException("Expected patch class not found in patch DEX");
        }
        Map<String, Method> map = new HashMap<>();
        for (Method m : cls.getMethods()) {
            map.put(methodKey(m), m);
        }
        return map;
    }

    private static Method patchMainActivityOnCreate(Method orig) {
        MutableMethodImplementation impl = new MutableMethodImplementation(orig.getImplementation());
        List<BuilderInstruction> insns = impl.getInstructions();

        int enterIdx = -1;
        int setContentIdx = -1;
        BuilderInstruction35c enterInst = null;

        for (int i = 0; i < insns.size(); i++) {
            BuilderInstruction bi = insns.get(i);
            if (bi instanceof BuilderInstruction35c) {
                BuilderInstruction35c c = (BuilderInstruction35c) bi;
                if (c.getReference() instanceof MethodReference) {
                    MethodReference mr = (MethodReference) c.getReference();
                    if ("Lcom/p61x/keyboard/MainActivity;".equals(mr.getDefiningClass())
                            && "enterImmersiveMode".equals(mr.getName())
                            && mr.getParameterTypes().isEmpty()) {
                        enterIdx = i;
                        enterInst = c;
                    } else if ("setContentView".equals(mr.getName())
                            && mr.getParameterTypes().size() == 1
                            && "Landroid/view/View;".equals(mr.getParameterTypes().get(0).toString())) {
                        setContentIdx = i;
                    }
                }
            }
        }

        if (enterIdx < 0 || setContentIdx < 0 || enterIdx >= setContentIdx) {
            throw new IllegalStateException("Unexpected onCreate layout: enterIdx=" + enterIdx + ", setContentIdx=" + setContentIdx);
        }

        BuilderInstruction35c movedEnter = new BuilderInstruction35c(
                enterInst.getOpcode(),
                enterInst.getRegisterCount(),
                enterInst.getRegisterC(),
                enterInst.getRegisterD(),
                enterInst.getRegisterE(),
                enterInst.getRegisterF(),
                enterInst.getRegisterG(),
                enterInst.getReference()
        );

        impl.removeInstruction(enterIdx);
        int newSetContentIdx = setContentIdx - 1;
        BuilderInstruction check = impl.getInstructions().get(newSetContentIdx);
        if (!(check instanceof BuilderInstruction35c)
                || !(((BuilderInstruction35c) check).getReference() instanceof MethodReference)
                || !"setContentView".equals(((MethodReference) ((BuilderInstruction35c) check).getReference()).getName())) {
            throw new IllegalStateException("setContentView verification failed at index " + newSetContentIdx);
        }
        impl.addInstruction(newSetContentIdx + 1, movedEnter);

        System.out.println("[OK] Moved MainActivity.enterImmersiveMode() from instr #" + enterIdx + " to after setContentView (#" + (newSetContentIdx + 1) + ")");

        return new ImmutableMethod(
                orig.getDefiningClass(), orig.getName(), orig.getParameters(),
                orig.getReturnType(), orig.getAccessFlags(), orig.getAnnotations(),
                orig.getHiddenApiRestrictions(), impl
        );
    }

    private static Method patchMainActivityWebViewOnPageFinished(Method orig) {
        MutableMethodImplementation impl = new MutableMethodImplementation(orig.getImplementation());
        List<BuilderInstruction> insns = impl.getInstructions();
        if (insns.size() < 2) {
            throw new IllegalStateException("Unexpected MainActivity$1.onPageFinished size: " + insns.size());
        }

        BuilderInstruction first = insns.get(0);
        if (!(first instanceof BuilderInstruction22c) || first.getOpcode() != Opcode.IGET_OBJECT) {
            throw new IllegalStateException("Expected IGET_OBJECT at instr #0 of MainActivity$1.onPageFinished");
        }
        BuilderInstruction22c iget = (BuilderInstruction22c) first;
        if (!(iget.getReference() instanceof FieldReference)) {
            throw new IllegalStateException("Expected FieldReference at instr #0");
        }
        FieldReference fr = (FieldReference) iget.getReference();
        if (!"this$0".equals(fr.getName()) || !"Lcom/p61x/keyboard/MainActivity;".equals(fr.getType())) {
            throw new IllegalStateException("Unexpected field at instr #0: " + fr);
        }
        int regActivity = iget.getRegisterA();

        int lastIdx = insns.size() - 1;
        if (insns.get(lastIdx).getOpcode() != Opcode.RETURN_VOID) {
            throw new IllegalStateException("Expected RETURN_VOID at end of MainActivity$1.onPageFinished");
        }

        BuilderInstruction35c notifyPatch = new BuilderInstruction35c(
                Opcode.INVOKE_STATIC,
                1,
                regActivity, 0, 0, 0, 0,
                new ImmutableMethodReference(
                        "Lcom/p61x/keyboard/P61xPatch;",
                        "onPageFinished",
                        Collections.singletonList("Lcom/p61x/keyboard/MainActivity;"),
                        "V"
                )
        );
        impl.addInstruction(lastIdx, notifyPatch);
        System.out.println("[OK] Hooked MainActivity$1.onPageFinished -> P61xPatch.onPageFinished(v" + regActivity + ")");

        return new ImmutableMethod(
                orig.getDefiningClass(), orig.getName(), orig.getParameters(),
                orig.getReturnType(), orig.getAccessFlags(), orig.getAnnotations(),
                orig.getHiddenApiRestrictions(), impl
        );
    }

    private static Method redirectNativeSetZoneParams(Method orig, int[] counter) {
        if (orig.getImplementation() == null) return orig;
        MutableMethodImplementation impl = new MutableMethodImplementation(orig.getImplementation());
        List<BuilderInstruction> insns = impl.getInstructions();
        boolean changed = false;

        for (int i = 0; i < insns.size(); i++) {
            BuilderInstruction bi = insns.get(i);
            if (bi instanceof BuilderInstruction3rc) {
                BuilderInstruction3rc c = (BuilderInstruction3rc) bi;
                if (c.getReference() instanceof MethodReference) {
                    MethodReference mr = (MethodReference) c.getReference();
                    if ("Lcom/p61x/keyboard/NativeDsp;".equals(mr.getDefiningClass())
                            && "nativeSetZoneParams".equals(mr.getName())) {
                        ImmutableMethodReference target = new ImmutableMethodReference(
                                "Lcom/p61x/keyboard/P61xAudioHelper;",
                                "setZoneParamsWithGlobalTranspose",
                                mr.getParameterTypes(),
                                mr.getReturnType()
                        );
                        impl.replaceInstruction(i, new BuilderInstruction3rc(
                                c.getOpcode(),
                                c.getStartRegister(),
                                c.getRegisterCount(),
                                target
                        ));
                        counter[0]++;
                        changed = true;
                    }
                }
            }
        }
        if (!changed) return orig;
        return new ImmutableMethod(
                orig.getDefiningClass(), orig.getName(), orig.getParameters(),
                orig.getReturnType(), orig.getAccessFlags(), orig.getAnnotations(),
                orig.getHiddenApiRestrictions(), impl
        );
    }

    private static Method replaceBodyKeepingSignature(Method orig, Method replacement) {
        if (replacement == null) {
            throw new IllegalStateException("Missing replacement method for " + orig.getDefiningClass() + "." + methodKey(orig));
        }
        return new ImmutableMethod(
                orig.getDefiningClass(), orig.getName(), orig.getParameters(),
                orig.getReturnType(), orig.getAccessFlags(), orig.getAnnotations(),
                orig.getHiddenApiRestrictions(), replacement.getImplementation()
        );
    }

    private static boolean isAddedHelperClass(String type) {
        return type.startsWith("Lcom/p61x/keyboard/P61xPatch")
                || type.startsWith("Lcom/p61x/keyboard/P61xUpdater")
                || type.equals("Lcom/p61x/keyboard/UpdateInstallReceiver;")
                || type.equals("Lcom/p61x/keyboard/UpdateInstallActivity;")
                || type.startsWith("Lcom/p61x/keyboard/P61xSoundPackManager")
                || type.startsWith("Lcom/p61x/keyboard/UsbMidiEnhanced")
                || type.startsWith("Lcom/p61x/keyboard/P61xAudioHelper")
                || type.startsWith("Lcom/p61x/keyboard/BleMidiHelper")
                || type.startsWith("Lcom/p61x/keyboard/P61xZoneManager")
                || type.startsWith("Lcom/p61x/keyboard/P61xPlaybackService")
                || type.startsWith("Lcom/p61x/keyboard/P61xBackupHelper")
                || type.startsWith("Lcom/p61x/keyboard/P61xUserTimbreHelper")
                || type.startsWith("Lcom/p61x/keyboard/P61xOctapadHelper");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("Usage: DexPatcher <orig.dex> <patch.dex> <out.dex>");
            System.exit(1);
        }
        File origFile = new File(args[0]);
        File patchFile = new File(args[1]);
        String outPath = args[2];

        Opcodes opcodes = Opcodes.forApi(27);
        DexBackedDexFile origDex = DexFileFactory.loadDexFile(origFile, opcodes);
        DexBackedDexFile patchDex = DexFileFactory.loadDexFile(patchFile, opcodes);

        Map<String, ClassDef> patchClasses = new HashMap<>();
        List<ClassDef> classesToAdd = new ArrayList<>();
        for (ClassDef cls : patchDex.getClasses()) {
            patchClasses.put(cls.getType(), cls);
            if (isAddedHelperClass(cls.getType())) {
                classesToAdd.add(cls);
                System.out.println("[OK] Adding helper class: " + cls.getType());
            }
        }

        Map<String, Method> patchMainMethods = indexMethods(patchClasses.get("Lcom/p61x/keyboard/MainActivity;"));
        Map<String, Method> patchBridgeMethods = indexMethods(patchClasses.get("Lcom/p61x/keyboard/MainActivity$MobileBridge;"));
        Map<String, Method> patchNativeMethods = indexMethods(patchClasses.get("Lcom/p61x/keyboard/NativeDsp;"));
        Map<String, Method> patchEngineMethods = indexMethods(patchClasses.get("Lcom/p61x/keyboard/P61xEngine;"));
        Map<String, Method> patchMidiMethods = indexMethods(patchClasses.get("Lcom/p61x/keyboard/UsbMidiController;"));

        List<String> newNativeDirectKeys = Arrays.asList(
                "nativeNoteOnCh(JIII)V",
                "nativeNoteOffCh(JII)V",
                "nativeSendPerformanceCcCh(JIII)V",
                "nativePitchBendCh(JII)V",
                "nativeSetZoneChannel(JII)V",
                "nativeSetZoneEnabled(JII)V",
                "nativeStartStreamDevice(JLjava/lang/String;DI)D",
                "nativeSetZoneVelocityCurve(JII)V",
                "nativeSetPatchRemain(JI)V",
                "nativeBeginPresetSwitch(J)V",
                "nativeReleaseHeldNotes(J)V",
                "nativeIsSfidInUse(JI)I",
                "nativeSetZoneGainTrim(JIF)V",
                "nativeSetDrumPadPro(JIIII)V",
                "nativeGetEngineHealth(J[F)V"
        );

        List<String> newBridgeKeys = Arrays.asList(
                "getAppVersion()Ljava/lang/String;",
                "checkGithubUpdate()V",
                "downloadAndInstallUpdate(Ljava/lang/String;)V",
                "openExternalUrl(Ljava/lang/String;)V",
                "rescanMidiDevices()Ljava/lang/String;",
                "setGlobalTranspose(I)I",
                "getGlobalTranspose()I",
                "startBleMidiScan(Z)V",
                "stopBleMidiScan()V",
                "connectBleMidiDevice(Ljava/lang/String;)V",
                "disconnectBleMidiDevice(Ljava/lang/String;)V",
                "getAudioRouteStatus()Ljava/lang/String;",
                "getSoundPacksStatus()Ljava/lang/String;",
                "downloadSoundPack(Ljava/lang/String;)V",
                "removeSoundPack(Ljava/lang/String;)Ljava/lang/String;",
                "setZoneChannel(II)Ljava/lang/String;",
                "setActiveZoneCount(I)Ljava/lang/String;",
                "setMaxZonesSetting(I)Ljava/lang/String;",
                "setZoneVelocityCurve(II)Ljava/lang/String;",
                "setPatchRemain(Z)Ljava/lang/String;",
                "exportBackupZipDialog()V",
                "importBackupZipDialog()V",
                "setZoneGainTrim(ID)Ljava/lang/String;",
                "updateUserTimbreMeta(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;D)Ljava/lang/String;",
                "deleteUserTimbre(Ljava/lang/String;)Ljava/lang/String;",
                "setOctapadCount(I)Ljava/lang/String;",
                "setDrumPadPro(IIII)Ljava/lang/String;",
                "saveDrumKit(Ljava/lang/String;)Ljava/lang/String;",
                "loadDrumKit(Ljava/lang/String;)Ljava/lang/String;",
                "getEngineHealth()Ljava/lang/String;",
                "saveControllerProfileWithOctapad(Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/String;"
        );

        Set<String> engineDirectReplacedKeys = new HashSet<>(Arrays.asList(
                "loadPersistedState()V",
                "loadSoundfontLruLocked(Ljava/lang/String;)I",
                "savePresetArrVal(Ljava/lang/String;II)V",
                "tickTelemetryAndWatchdog()V",
                "saveDrumPadsState()V",
                "listControllerProfilesArr()Lorg/json/JSONArray;"
        ));

        Set<String> engineVirtualReplacedKeys = new HashSet<>(Arrays.asList(
                "selectAudioConfig(Ljava/lang/String;I)Ljava/lang/String;",
                "applyPreset(Ljava/lang/String;I)V",
                "setZoneTimbre(ILjava/lang/String;)Ljava/lang/String;",
                "setZoneVolume(II)V",
                "setZoneMute(IZ)V",
                "setZoneSolo(IZ)V",
                "setZoneFx(ILjava/lang/String;I)V",
                "setZoneChorus(II)V",
                "setZoneEnvelope(III)V",
                "setZoneEq(IFFFFF)V",
                "setZoneParams(IIIIIIIIZ)V",
                "sendNoteOn(II)V",
                "sendNoteOff(I)V",
                "sendRawMidi(Ljava/lang/String;)V",
                "getDrumPadsStateJson()Ljava/lang/String;",
                "triggerDrumPad(II)V",
                "stopDrumPad(I)V",
                "setDrumPadVolume(II)V",
                "setDrumPadMute(IZ)V",
                "setDrumPadLoop(IZ)V",
                "setDrumPadSample(ILjava/lang/String;)Ljava/lang/String;",
                "importCustomDrumUri(ILandroid/net/Uri;)Ljava/lang/String;",
                "importCustomSf2Uri(Landroid/net/Uri;)Ljava/lang/String;",
                "saveControllerProfile(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                "loadControllerProfile(Ljava/lang/String;)Ljava/lang/String;"
        ));

        List<String> addedEngineVirtualKeys = Arrays.asList(
                "getContextForPatch()Landroid/content/Context;",
                "getConfigDirForPatch()Ljava/io/File;",
                "getDspPtrForPatch()J",
                "fixPadSemitonesForPatch()V",
                "getHwBlockSizeForPatch()I",
                "getHwSampleRateForPatch()I",
                "getLatencyMsForPatch()D",
                "applyAudioConfigForPatch(Ljava/lang/String;I)Ljava/lang/String;",
                "applyAudioBlockSizeForPatch(I)Ljava/lang/String;",
                "setZoneChannel(II)Ljava/lang/String;",
                "setActiveZoneCount(I)Ljava/lang/String;",
                "setMaxZonesSetting(I)Ljava/lang/String;",
                "setZoneVelocityCurve(II)Ljava/lang/String;",
                "setPatchRemain(Z)Ljava/lang/String;",
                "reloadAfterBackup()Ljava/lang/String;",
                "setZoneGainTrim(ID)Ljava/lang/String;",
                "updateUserTimbreMeta(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;D)Ljava/lang/String;",
                "deleteUserTimbre(Ljava/lang/String;)Ljava/lang/String;",
                "setOctapadCount(I)Ljava/lang/String;",
                "setDrumPadPro(IIII)Ljava/lang/String;",
                "saveDrumKit(Ljava/lang/String;)Ljava/lang/String;",
                "loadDrumKit(Ljava/lang/String;)Ljava/lang/String;",
                "getEngineHealthJson()Ljava/lang/String;",
                "saveControllerProfileWithOctapad(Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/String;"
        );

        Set<String> midiReplacedKeys = new HashSet<>(Arrays.asList(
                "start()V",
                "stop()V",
                "getActivePortName()Ljava/lang/String;",
                "listInputPortsJson()Lorg/json/JSONArray;",
                "selectInputPort(Ljava/lang/String;)V"
        ));

        List<ClassDef> outClasses = new ArrayList<>();
        boolean patchedMain = false;
        boolean patchedMain1 = false;
        boolean patchedBridge = false;
        boolean patchedNative = false;
        boolean patchedEngine = false;
        boolean patchedMidi = false;
        int[] redirectedZoneParams = new int[] { 0 };

        for (ClassDef cls : origDex.getClasses()) {
            String type = cls.getType();
            if ("Lcom/p61x/keyboard/MainActivity;".equals(type)) {
                List<Method> newDirect = new ArrayList<>();
                boolean replacedEnter = false;
                boolean replacedLambda0 = false;
                for (Method m : cls.getDirectMethods()) {
                    String k = methodKey(m);
                    if ("enterImmersiveMode()V".equals(k)) {
                        newDirect.add(replaceBodyKeepingSignature(m, patchMainMethods.get(k)));
                        replacedEnter = true;
                        System.out.println("[OK] Replaced MainActivity.enterImmersiveMode()V");
                    } else if ("lambda$onCreate$0()V".equals(k)) {
                        newDirect.add(replaceBodyKeepingSignature(m, patchMainMethods.get(k)));
                        replacedLambda0 = true;
                        System.out.println("[OK] Replaced MainActivity.lambda$onCreate$0()V");
                    } else {
                        newDirect.add(m);
                    }
                }
                if (!replacedEnter || !replacedLambda0) {
                    throw new IllegalStateException("Missing MainActivity direct methods");
                }

                List<Method> newVirtual = new ArrayList<>();
                boolean patchedOnCreate = false;
                boolean replacedOnResume = false;
                boolean replacedOnDestroy = false;
                boolean wrappedOnActivityResult = false;
                for (Method m : cls.getVirtualMethods()) {
                    String k = methodKey(m);
                    if ("onCreate(Landroid/os/Bundle;)V".equals(k)) {
                        newVirtual.add(patchMainActivityOnCreate(m));
                        patchedOnCreate = true;
                    } else if ("onResume()V".equals(k)) {
                        newVirtual.add(replaceBodyKeepingSignature(m, patchMainMethods.get(k)));
                        replacedOnResume = true;
                        System.out.println("[OK] Replaced MainActivity.onResume()V");
                    } else if ("onDestroy()V".equals(k)) {
                        newVirtual.add(replaceBodyKeepingSignature(m, patchMainMethods.get(k)));
                        replacedOnDestroy = true;
                        System.out.println("[OK] Replaced MainActivity.onDestroy()V");
                    } else if ("onActivityResult(IILandroid/content/Intent;)V".equals(k)) {
                        newDirect.add(new ImmutableMethod(
                                m.getDefiningClass(), "onActivityResult$orig", m.getParameters(),
                                m.getReturnType(), AccessFlags.PRIVATE.getValue(), m.getAnnotations(),
                                m.getHiddenApiRestrictions(), m.getImplementation()
                        ));
                        newVirtual.add(replaceBodyKeepingSignature(m, patchMainMethods.get(k)));
                        wrappedOnActivityResult = true;
                        System.out.println("[OK] Wrapped MainActivity.onActivityResult()V with Backup ZIP handler");
                    } else {
                        newVirtual.add(m);
                    }
                }
                for (String addedKey : Arrays.asList(
                        "onWindowFocusChanged(Z)V",
                        "dispatchPatchEvent(Lorg/json/JSONObject;)V",
                        "onRequestPermissionsResult(I[Ljava/lang/String;[I)V"
                )) {
                    Method am = patchMainMethods.get(addedKey);
                    if (am == null) throw new IllegalStateException("Missing MainActivity method in patch: " + addedKey);
                    newVirtual.add(am);
                    System.out.println("[OK] Added MainActivity." + addedKey);
                }

                if (!patchedOnCreate || !replacedOnResume || !replacedOnDestroy || !wrappedOnActivityResult) {
                    throw new IllegalStateException("Missing MainActivity virtual methods");
                }

                outClasses.add(new ImmutableClassDef(
                        cls.getType(), cls.getAccessFlags(), cls.getSuperclass(), cls.getInterfaces(),
                        cls.getSourceFile(), cls.getAnnotations(), cls.getStaticFields(), cls.getInstanceFields(),
                        newDirect, newVirtual
                ));
                patchedMain = true;
            } else if ("Lcom/p61x/keyboard/MainActivity$1;".equals(type)) {
                List<Method> newVirtual = new ArrayList<>();
                boolean hooked = false;
                for (Method m : cls.getVirtualMethods()) {
                    if ("onPageFinished(Landroid/webkit/WebView;Ljava/lang/String;)V".equals(methodKey(m))) {
                        newVirtual.add(patchMainActivityWebViewOnPageFinished(m));
                        hooked = true;
                    } else {
                        newVirtual.add(m);
                    }
                }
                if (!hooked) throw new IllegalStateException("Missing MainActivity$1.onPageFinished");
                outClasses.add(new ImmutableClassDef(
                        cls.getType(), cls.getAccessFlags(), cls.getSuperclass(), cls.getInterfaces(),
                        cls.getSourceFile(), cls.getAnnotations(), cls.getStaticFields(), cls.getInstanceFields(),
                        cls.getDirectMethods(), newVirtual
                ));
                patchedMain1 = true;
            } else if ("Lcom/p61x/keyboard/MainActivity$MobileBridge;".equals(type)) {
                List<Method> newVirtual = new ArrayList<>();
                Set<String> existing = new HashSet<>();
                for (Method m : cls.getVirtualMethods()) {
                    newVirtual.add(m);
                    existing.add(methodKey(m));
                }
                for (String key : newBridgeKeys) {
                    if (existing.contains(key)) {
                        throw new IllegalStateException("Bridge method already exists: " + key);
                    }
                    Method added = patchBridgeMethods.get(key);
                    if (added == null) {
                        throw new IllegalStateException("Missing new bridge method in patch: " + key);
                    }
                    newVirtual.add(added);
                    System.out.println("[OK] Added @JavascriptInterface MainActivity$MobileBridge." + key);
                }
                outClasses.add(new ImmutableClassDef(
                        cls.getType(), cls.getAccessFlags(), cls.getSuperclass(), cls.getInterfaces(),
                        cls.getSourceFile(), cls.getAnnotations(), cls.getStaticFields(), cls.getInstanceFields(),
                        cls.getDirectMethods(), newVirtual
                ));
                patchedBridge = true;
            } else if ("Lcom/p61x/keyboard/NativeDsp;".equals(type)) {
                List<Method> newDirect = new ArrayList<>();
                Set<String> existing = new HashSet<>();
                for (Method m : cls.getDirectMethods()) {
                    newDirect.add(m);
                    existing.add(methodKey(m));
                }
                for (String nk : newNativeDirectKeys) {
                    if (existing.contains(nk)) {
                        throw new IllegalStateException("NativeDsp method already exists: " + nk);
                    }
                    Method nm = patchNativeMethods.get(nk);
                    if (nm == null) {
                        throw new IllegalStateException("Missing NativeDsp method in patch: " + nk);
                    }
                    newDirect.add(nm);
                    System.out.println("[OK] Added NativeDsp." + nk);
                }
                outClasses.add(new ImmutableClassDef(
                        cls.getType(), cls.getAccessFlags(), cls.getSuperclass(), cls.getInterfaces(),
                        cls.getSourceFile(), cls.getAnnotations(), cls.getStaticFields(), cls.getInstanceFields(),
                        newDirect, cls.getVirtualMethods()
                ));
                patchedNative = true;
            } else if ("Lcom/p61x/keyboard/P61xEngine;".equals(type)) {
                List<Method> newDirect = new ArrayList<>();
                boolean wrappedPads = false;
                boolean wrappedSaveApp = false;
                boolean wrappedInitDrums = false;
                int directReplaced = 0;
                for (Method m : cls.getDirectMethods()) {
                    String k = methodKey(m);
                    if ("loadAllContinuousPads()V".equals(k)) {
                        newDirect.add(new ImmutableMethod(
                                m.getDefiningClass(), "loadAllContinuousPads$orig", m.getParameters(),
                                m.getReturnType(), AccessFlags.PRIVATE.getValue(), m.getAnnotations(),
                                m.getHiddenApiRestrictions(), m.getImplementation()
                        ));
                        newDirect.add(replaceBodyKeepingSignature(m, patchEngineMethods.get(k)));
                        wrappedPads = true;
                        System.out.println("[OK] Wrapped P61xEngine.loadAllContinuousPads()V with Throwable guard");
                    } else if ("saveAppState()V".equals(k)) {
                        newDirect.add(new ImmutableMethod(
                                m.getDefiningClass(), "saveAppState$orig", m.getParameters(),
                                m.getReturnType(), AccessFlags.PRIVATE.getValue(), m.getAnnotations(),
                                m.getHiddenApiRestrictions(), m.getImplementation()
                        ));
                        newDirect.add(replaceBodyKeepingSignature(m, patchEngineMethods.get(k)));
                        wrappedSaveApp = true;
                        System.out.println("[OK] Wrapped P61xEngine.saveAppState()V with max_zones persistence");
                    } else if ("initDrumPads()V".equals(k)) {
                        newDirect.add(new ImmutableMethod(
                                m.getDefiningClass(), "initDrumPads$orig", m.getParameters(),
                                m.getReturnType(), AccessFlags.PRIVATE.getValue(), m.getAnnotations(),
                                m.getHiddenApiRestrictions(), m.getImplementation()
                        ));
                        newDirect.add(replaceBodyKeepingSignature(m, patchEngineMethods.get(k)));
                        wrappedInitDrums = true;
                        System.out.println("[OK] Wrapped P61xEngine.initDrumPads()V with 0..16 Octapad upgrade");
                    } else if (engineDirectReplacedKeys.contains(k)) {
                        newDirect.add(replaceBodyKeepingSignature(m, patchEngineMethods.get(k)));
                        directReplaced++;
                        System.out.println("[OK] Upgraded P61xEngine." + k);
                    } else {
                        newDirect.add(redirectNativeSetZoneParams(m, redirectedZoneParams));
                    }
                }
                if (!wrappedPads || !wrappedSaveApp || !wrappedInitDrums || directReplaced != engineDirectReplacedKeys.size()) {
                    throw new IllegalStateException("P61xEngine direct patch count mismatch: directReplaced=" + directReplaced);
                }

                List<Method> newVirtual = new ArrayList<>();
                boolean wrappedInitJson = false;
                int virtualReplaced = 0;
                for (Method m : cls.getVirtualMethods()) {
                    String k = methodKey(m);
                    if ("getInitialStateJson()Ljava/lang/String;".equals(k)) {
                        newDirect.add(new ImmutableMethod(
                                m.getDefiningClass(), "getInitialStateJson$orig", m.getParameters(),
                                m.getReturnType(), AccessFlags.PRIVATE.getValue(), m.getAnnotations(),
                                m.getHiddenApiRestrictions(), m.getImplementation()
                        ));
                        newVirtual.add(replaceBodyKeepingSignature(m, patchEngineMethods.get(k)));
                        wrappedInitJson = true;
                        System.out.println("[OK] Wrapped P61xEngine.getInitialStateJson() with multi-zone state");
                    } else if (engineVirtualReplacedKeys.contains(k)) {
                        newVirtual.add(replaceBodyKeepingSignature(m, patchEngineMethods.get(k)));
                        virtualReplaced++;
                        System.out.println("[OK] Upgraded P61xEngine." + k);
                    } else {
                        newVirtual.add(redirectNativeSetZoneParams(m, redirectedZoneParams));
                    }
                }
                if (!wrappedInitJson || virtualReplaced != engineVirtualReplacedKeys.size()) {
                    throw new IllegalStateException("P61xEngine virtual patch count mismatch: virtualReplaced=" + virtualReplaced);
                }

                for (String ek : addedEngineVirtualKeys) {
                    Method em = patchEngineMethods.get(ek);
                    if (em == null) throw new IllegalStateException("Missing added P61xEngine helper: " + ek);
                    newVirtual.add(em);
                    System.out.println("[OK] Added P61xEngine." + ek);
                }

                System.out.println("[OK] Redirected " + redirectedZoneParams[0] + " remaining NativeDsp.nativeSetZoneParams calls -> P61xAudioHelper");

                outClasses.add(new ImmutableClassDef(
                        cls.getType(), cls.getAccessFlags(), cls.getSuperclass(), cls.getInterfaces(),
                        cls.getSourceFile(), cls.getAnnotations(), cls.getStaticFields(), cls.getInstanceFields(),
                        newDirect, newVirtual
                ));
                patchedEngine = true;
            } else if ("Lcom/p61x/keyboard/UsbMidiController;".equals(type)) {
                List<Method> newDirect = new ArrayList<>();
                boolean replacedDispatch = false;
                for (Method m : cls.getDirectMethods()) {
                    String k = methodKey(m);
                    if ("dispatchMessage(Ljava/lang/String;III)V".equals(k)) {
                        newDirect.add(replaceBodyKeepingSignature(m, patchMidiMethods.get(k)));
                        replacedDispatch = true;
                        System.out.println("[OK] Upgraded UsbMidiController.dispatchMessage -> per-channel DSP");
                    } else {
                        newDirect.add(m);
                    }
                }
                if (!replacedDispatch) {
                    throw new IllegalStateException("Missing UsbMidiController.dispatchMessage");
                }
                List<Method> newVirtual = new ArrayList<>();
                int replacedCount = 0;
                for (Method m : cls.getVirtualMethods()) {
                    String k = methodKey(m);
                    if (midiReplacedKeys.contains(k)) {
                        newVirtual.add(replaceBodyKeepingSignature(m, patchMidiMethods.get(k)));
                        replacedCount++;
                        System.out.println("[OK] Upgraded UsbMidiController." + k + " -> UsbMidiEnhanced");
                    } else {
                        newVirtual.add(m);
                    }
                }
                if (replacedCount != midiReplacedKeys.size()) {
                    throw new IllegalStateException("Expected " + midiReplacedKeys.size() + " UsbMidiController methods, replaced " + replacedCount);
                }
                Method dispatchHook = patchMidiMethods.get("onEnhancedMidiBytes(Ljava/lang/String;[BII)V");
                if (dispatchHook == null) throw new IllegalStateException("Missing UsbMidiController.onEnhancedMidiBytes");
                newVirtual.add(dispatchHook);
                System.out.println("[OK] Added UsbMidiController.onEnhancedMidiBytes(String,byte[],int,int)V");

                outClasses.add(new ImmutableClassDef(
                        cls.getType(), cls.getAccessFlags(), cls.getSuperclass(), cls.getInterfaces(),
                        cls.getSourceFile(), cls.getAnnotations(), cls.getStaticFields(), cls.getInstanceFields(),
                        newDirect, newVirtual
                ));
                patchedMidi = true;
            } else {
                outClasses.add(cls);
            }
        }

        if (!patchedMain || !patchedMain1 || !patchedBridge || !patchedNative || !patchedEngine || !patchedMidi) {
            throw new IllegalStateException("Failed to patch all target classes");
        }
        outClasses.addAll(classesToAdd);

        ImmutableDexFile newDex = new ImmutableDexFile(opcodes, outClasses);
        DexFileFactory.writeDexFile(outPath, newDex);
        System.out.println("[DONE] Wrote patched DEX to " + outPath + " (" + outClasses.size() + " classes, orig=" + origDex.getClasses().size() + ")");
    }
}
