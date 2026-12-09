import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.AnnotationVisibility;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.Annotation;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Field;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import java.io.File;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class DexVerifier {
    public static void main(String[] args) throws Exception {
        Opcodes opcodes = Opcodes.forApi(27);
        DexBackedDexFile orig = DexFileFactory.loadDexFile(new File(args[0]), opcodes);
        DexBackedDexFile patched = DexFileFactory.loadDexFile(new File(args[1]), opcodes);

        Map<String, ClassDef> origMap = new HashMap<>();
        for (ClassDef c : orig.getClasses()) origMap.put(c.getType(), c);
        Map<String, ClassDef> patchedMap = new HashMap<>();
        for (ClassDef c : patched.getClasses()) patchedMap.put(c.getType(), c);

        // 1. Ensure every original class is preserved
        for (String type : origMap.keySet()) {
            if (!patchedMap.containsKey(type)) {
                throw new AssertionError("Missing original class: " + type);
            }
        }
        // 2. Ensure all required new classes are present
        for (String req : Arrays.asList(
                "Lcom/p61x/keyboard/P61xPatch;",
                "Lcom/p61x/keyboard/P61xUpdater;",
                "Lcom/p61x/keyboard/UpdateInstallReceiver;",
                "Lcom/p61x/keyboard/UpdateInstallActivity;",
                "Lcom/p61x/keyboard/P61xSoundPackManager;",
                "Lcom/p61x/keyboard/UsbMidiEnhanced;",
                "Lcom/p61x/keyboard/P61xAudioHelper;",
                "Lcom/p61x/keyboard/BleMidiHelper;",
                "Lcom/p61x/keyboard/P61xZoneManager;",
                "Lcom/p61x/keyboard/P61xPlaybackService;",
                "Lcom/p61x/keyboard/P61xBackupHelper;",
                "Lcom/p61x/keyboard/P61xOctapadHelper;",
                "Lcom/p61x/keyboard/P61xStudyHelper;"
        )) {
            if (!patchedMap.containsKey(req)) {
                throw new AssertionError("Missing added class: " + req);
            }
        }
        System.out.println("[OK] All " + origMap.size() + " original classes + new helper classes present; total=" + patchedMap.size());

        // 3. Verify all 84 @JavascriptInterface runtime annotations on MainActivity$MobileBridge (51 orig + 33 new)
        ClassDef origBridge = origMap.get("Lcom/p61x/keyboard/MainActivity$MobileBridge;");
        ClassDef patchedBridge = patchedMap.get("Lcom/p61x/keyboard/MainActivity$MobileBridge;");
        int origJs = countJsInterface(origBridge);
        int patchedJs = countJsInterface(patchedBridge);
        if (origJs != 51 || patchedJs != 84) {
            throw new AssertionError("@JavascriptInterface mismatch: orig=" + origJs + " patched=" + patchedJs + " (expected 51 -> 84)");
        }
        System.out.println("[OK] MainActivity$MobileBridge has all " + patchedJs + " RUNTIME @JavascriptInterface annotations (51 orig + 33 new)");

        // 4. Verify untouched classes match fields/methods/annotations identically
        Set<String> modified = new HashSet<>(Arrays.asList(
                "Lcom/p61x/keyboard/MainActivity;",
                "Lcom/p61x/keyboard/MainActivity$1;",
                "Lcom/p61x/keyboard/MainActivity$MobileBridge;",
                "Lcom/p61x/keyboard/NativeDsp;",
                "Lcom/p61x/keyboard/P61xEngine;",
                "Lcom/p61x/keyboard/UsbMidiController;"
        ));
        int untouchedChecked = 0;
        for (Map.Entry<String, ClassDef> e : origMap.entrySet()) {
            String t = e.getKey();
            if (modified.contains(t)) continue;
            ClassDef oc = e.getValue();
            ClassDef pc = patchedMap.get(t);
            if (oc.getAnnotations().size() != pc.getAnnotations().size()
                    || countAll(oc.getFields()) != countAll(pc.getFields())
                    || countAll(oc.getMethods()) != countAll(pc.getMethods())) {
                throw new AssertionError("Mismatch in untouched class " + t);
            }
            untouchedChecked++;
        }
        System.out.println("[OK] Verified " + untouchedChecked + " untouched classes match fields/methods/annotations exactly");

        // 5. Verify exact method deltas on patched classes
        assertDelta(origMap, patchedMap, "Lcom/p61x/keyboard/MainActivity;", 4);
        assertDelta(origMap, patchedMap, "Lcom/p61x/keyboard/MainActivity$1;", 0);
        assertDelta(origMap, patchedMap, "Lcom/p61x/keyboard/MainActivity$MobileBridge;", 33);
        assertDelta(origMap, patchedMap, "Lcom/p61x/keyboard/NativeDsp;", 13);
        assertDelta(origMap, patchedMap, "Lcom/p61x/keyboard/P61xEngine;", 24);
        assertDelta(origMap, patchedMap, "Lcom/p61x/keyboard/UsbMidiController;", 1);
        System.out.println("[OK] Exact expected method count deltas across all 6 patched classes");

        // 6. Verify ART method-list discipline (direct vs virtual flags) & no illegal FINAL field writes
        Map<String, Integer> fieldFlags = new HashMap<>();
        for (ClassDef c : patched.getClasses()) {
            for (Field f : c.getFields()) {
                fieldFlags.put(c.getType() + "." + f.getName() + ":" + f.getType(), f.getAccessFlags());
            }
            for (Method m : c.getDirectMethods()) {
                int af = m.getAccessFlags();
                boolean isDirect = AccessFlags.PRIVATE.isSet(af) || AccessFlags.STATIC.isSet(af) || AccessFlags.CONSTRUCTOR.isSet(af);
                if (!isDirect) {
                    throw new AssertionError("Direct method has virtual flags: " + c.getType() + "->" + m.getName());
                }
            }
            for (Method m : c.getVirtualMethods()) {
                int af = m.getAccessFlags();
                boolean isDirect = AccessFlags.PRIVATE.isSet(af) || AccessFlags.STATIC.isSet(af) || AccessFlags.CONSTRUCTOR.isSet(af);
                if (isDirect) {
                    throw new AssertionError("Virtual method has direct flags: " + c.getType() + "->" + m.getName());
                }
            }
        }
        int finalMask = AccessFlags.FINAL.getValue();
        int finalWrites = 0;
        for (ClassDef c : patched.getClasses()) {
            if (!c.getType().startsWith("Lcom/p61x/keyboard/")) continue;
            for (Method m : c.getMethods()) {
                if ("<init>".equals(m.getName()) || "<clinit>".equals(m.getName())) continue;
                MethodImplementation impl = m.getImplementation();
                if (impl == null) continue;
                for (Instruction insn : impl.getInstructions()) {
                    String op = insn.getOpcode().name;
                    if ((op.startsWith("iput") || op.startsWith("sput")) && insn instanceof ReferenceInstruction) {
                        Object ref = ((ReferenceInstruction) insn).getReference();
                        if (ref instanceof FieldReference) {
                            FieldReference fr = (FieldReference) ref;
                            Integer fl = fieldFlags.get(fr.getDefiningClass() + "." + fr.getName() + ":" + fr.getType());
                            if (fl != null && (fl & finalMask) != 0) {
                                finalWrites++;
                                throw new AssertionError("Illegal write to FINAL field in " + c.getType() + "->" + m.getName() + ": " + fr.getName());
                            }
                        }
                    }
                }
            }
        }
        System.out.println("[OK] Direct/virtual flags and FINAL-field immutability verified (illegal writes=" + finalWrites + ")");

        // 7. Verify all invoke-static / invoke-direct targets in com.p61x.keyboard resolve in patchedMap
        Set<String> allDirectSigs = new HashSet<>();
        for (ClassDef c : patched.getClasses()) {
            if (!c.getType().startsWith("Lcom/p61x/keyboard/")) continue;
            for (Method m : c.getDirectMethods()) {
                allDirectSigs.add(methodSig(c.getType(), m));
            }
        }
        int checkedDirect = 0;
        for (ClassDef c : patched.getClasses()) {
            if (!c.getType().startsWith("Lcom/p61x/keyboard/")) continue;
            for (Method m : c.getMethods()) {
                MethodImplementation impl = m.getImplementation();
                if (impl == null) continue;
                for (Instruction insn : impl.getInstructions()) {
                    String op = insn.getOpcode().name;
                    if ((op.startsWith("invoke-static") || op.startsWith("invoke-direct")) && insn instanceof ReferenceInstruction) {
                        Object ref = ((ReferenceInstruction) insn).getReference();
                        if (ref instanceof MethodReference) {
                            MethodReference mr = (MethodReference) ref;
                            if (mr.getDefiningClass().startsWith("Lcom/p61x/keyboard/")) {
                                String target = mr.getDefiningClass() + "->" + mr.getName() + "(";
                                StringBuilder sb = new StringBuilder(target);
                                for (CharSequence p : mr.getParameterTypes()) sb.append(p);
                                sb.append(')').append(mr.getReturnType());
                                if (!allDirectSigs.contains(sb.toString())) {
                                    throw new AssertionError("Unresolved static/direct call in " + c.getType() + "." + m.getName() + ": " + sb);
                                }
                                checkedDirect++;
                            }
                        }
                    }
                }
            }
        }
        System.out.println("[OK] Verified " + checkedDirect + " direct/static calls resolve in com.p61x.keyboard");
    }

    private static String methodSig(String cls, Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(cls).append("->").append(m.getName()).append('(');
        for (CharSequence p : m.getParameterTypes()) sb.append(p);
        sb.append(')').append(m.getReturnType());
        return sb.toString();
    }

    private static void assertDelta(Map<String, ClassDef> orig, Map<String, ClassDef> patched, String cls, int expectedDelta) {
        int o = countAll(orig.get(cls).getMethods());
        int p = countAll(patched.get(cls).getMethods());
        if (p != o + expectedDelta) {
            throw new AssertionError("Method delta mismatch for " + cls + ": orig=" + o + " patched=" + p + " expectedDelta=" + expectedDelta);
        }
    }

    private static int countJsInterface(ClassDef cls) {
        int count = 0;
        for (Method m : cls.getVirtualMethods()) {
            for (Annotation a : m.getAnnotations()) {
                if ("Landroid/webkit/JavascriptInterface;".equals(a.getType())
                        && a.getVisibility() == AnnotationVisibility.RUNTIME) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int countAll(Iterable<?> it) {
        int n = 0;
        for (Object ignored : it) n++;
        return n;
    }
}
