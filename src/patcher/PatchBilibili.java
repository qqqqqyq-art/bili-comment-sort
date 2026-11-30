import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction31i;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

class PatchBilibili {
    private record Target(String dex, String owner, String name, String returnType, int parameters,
                          UnaryOperator<MethodImplementation> apply) {
        Target(String dex, String owner, String name, String returnType,
               UnaryOperator<MethodImplementation> apply) {
            this(dex, owner, name, returnType, -1, apply);
        }
    }

    private static final String UNDER_PLAYER =
        "Lcom/bilibili/ship/theseus2/united/page/underplayerfeature/a;";
    private static final String UNDER_PLAYER_AD =
        "Lcom/bilibili/ship/theseus2/ugc/ad/AndroidUnderPlayerAdService;";
    private static final String RANKER = "Llocal/bilicomments/CommentOrdering;";
    private static final String KMOSS = "Lcom/bapis/bilibili/main/community/reply/v1/KReplyMoss;";
    private static final String COMPOSER = "Landroidx/compose/runtime/Composer;";
    private static final String PAINTER = "Landroidx/compose/ui/graphics/painter/Painter;";
    private static final int UP_VECTOR_RESOURCE = 0x7f0811bc; // drawable/ic_info_uploader_name

    private static List<Target> targets() {
        var list = new ArrayList<>(List.of(
            new Target("classes25.dex", "Lopx1;", "getEnabled", "Z",
                body -> constantFalse(body, "dd_ad_pausedpage_enable")),
            new Target("classes11.dex", "Ld00;", "invoke", "Ljava/lang/Object;",
                body -> replaceBoolean(body, "dd_ad_pausedpage_enable")),
            new Target("classes19.dex", UNDER_PLAYER, "a", UNDER_PLAYER.replace(";", "$a;"),
                PatchBilibili::skipAdRegistration),
            new Target("classes18.dex", UNDER_PLAYER_AD, "showAdContainer", "V",
                PatchBilibili::keepLegacyAdCollapsed)
        ));
        list.addAll(List.of(
            new Target("classes12.dex", "Lcom/bilibili/lib/moss/api/MossServiceImp;", "asyncUnaryCall", "V", 4,
                body -> networkHook(body, "interceptJava", 9, 6, 7)),
            new Target("classes6.dex", "Lcom/bilibili/app/comment3/reducer/MainListReducer$handleSwitchSortMode$2;",
                "invokeSuspend", "Ljava/lang/Object;",
                body -> cycleBefore(body, "/data/source/v1/e;->a(", "cycleV3", 12)),
            new Target("classes28.dex", "Lkntr/common/comment/card/reducer/SortReducerKt$onSortAction$1;",
                "invokeSuspend", "Ljava/lang/Object;",
                body -> cycleBefore(body, "Lpyh2;", "cycleKmp", 8)),
            new Target("classes28.dex", "Lcom/bilibili/compose/iconfont/BiliIconfont;",
                "getUploader_name_square_line_500", PAINTER, 2, PatchBilibili::useBundledUploaderVector)
        ));
        list.addAll(kmpTransportTargets());
        return list;
    }

    private static MethodImplementation useBundledUploaderVector(MethodImplementation body) {
        var copy = new MutableMethodImplementation(body);
        var instructions = copy.getInstructions();
        for (int index = 2; index < instructions.size(); index++) {
            var invocation = instructions.get(index);
            if (invocation.getOpcode() != Opcode.INVOKE_STATIC
                || !references(invocation, "->rememberIconFontPainterByChar(C" + COMPOSER + "I)" + PAINTER)) continue;
            var glyph = instructions.get(index - 2);
            if (!(invocation instanceof FiveRegisterInstruction registers) || registers.getRegisterCount() != 3
                || !(glyph instanceof NarrowLiteralInstruction literal) || literal.getNarrowLiteral() != 0xeb79
                || !(glyph instanceof OneRegisterInstruction register)
                || register.getRegisterA() != registers.getRegisterC()) {
                throw new IllegalStateException("Unexpected uploader icon painter implementation");
            }
            copy.replaceInstruction(index - 2, new BuilderInstruction31i(Opcode.CONST,
                register.getRegisterA(), UP_VECTOR_RESOURCE));
            copy.replaceInstruction(index, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 3,
                registers.getRegisterC(), registers.getRegisterD(), registers.getRegisterE(), 0, 0,
                new ImmutableMethodReference("Landroidx/compose/ui/res/PainterResources_androidKt;",
                    "painterResource", List.of("I", COMPOSER, "I"), PAINTER)));
            return copy;
        }
        throw new IllegalStateException("Missing uploader icon painter");
    }

    private static List<Target> kmpTransportTargets() {
        return List.of(
            new Target("classes38.dex", KMOSS, "mainList", "V", 5,
                body -> networkHook(body, "interceptKmp", 15, 10, 13)),
            new Target("classes38.dex", KMOSS, "mainList", "V", 2,
                body -> networkHook(body, "interceptKmp", 6, 4, 5)),
            new Target("classes38.dex", KMOSS, "detailList", "V", 5,
                body -> networkHook(body, "interceptKmpDetail", 15, 10, 13)),
            new Target("classes38.dex", KMOSS, "detailList", "V", 2,
                body -> networkHook(body, "interceptKmpDetail", 6, 4, 5))
        );
    }

    private static MethodImplementation networkHook(MethodImplementation body, String function, int registers,
                                                    int request, int handler) {
        if (body.getRegisterCount() != registers) throw new IllegalStateException("Network registers changed");
        var copy = new MutableMethodImplementation(body);
        var original = copy.newLabelForIndex(0);
        copy.addInstruction(0, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, request, handler, 0, 0, 0,
            new ImmutableMethodReference(RANKER, function, List.of("Ljava/lang/Object;", "Ljava/lang/Object;"), "Z")));
        copy.addInstruction(1, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
        copy.addInstruction(2, new BuilderInstruction21t(Opcode.IF_EQZ, 0, original));
        copy.addInstruction(3, new BuilderInstruction10x(Opcode.RETURN_VOID));
        return copy;
    }

    private static MethodImplementation cycleBefore(MethodImplementation body, String anchor, String function, int arg) {
        var copy = new MutableMethodImplementation(body);
        int insertion = -1;
        var instructions = copy.getInstructions();
        for (int index = 0; index < instructions.size(); index++) {
            var instruction = instructions.get(index);
            if ((instruction.getOpcode() == Opcode.NEW_INSTANCE || instruction.getOpcode() == Opcode.INVOKE_STATIC_RANGE) &&
                references(instruction, anchor)) {
                if (insertion != -1) throw new IllegalStateException("Multiple sorting action anchors");
                insertion = index;
            }
        }
        if (insertion == -1) throw new IllegalStateException("Missing comment sorting action " + anchor);
        copy.addInstruction(insertion, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, arg, 0, 0, 0, 0,
            new ImmutableMethodReference(RANKER, function, List.of("Ljava/lang/Object;"), "V")));
        return copy;
    }

    private static List<Instruction> instructions(MethodImplementation body) {
        var result = new ArrayList<Instruction>();
        body.getInstructions().forEach(result::add);
        return result;
    }

    private static boolean references(Instruction instruction, String value) {
        return instruction instanceof ReferenceInstruction r && r.getReference().toString().contains(value);
    }

    private static MethodImplementation constantFalse(MethodImplementation body, String anchor) {
        if (instructions(body).stream().noneMatch(i -> references(i, anchor))) {
            throw new IllegalStateException("Missing config key " + anchor);
        }
        return new ImmutableMethodImplementation(body.getRegisterCount(), List.of(
            new BuilderInstruction11n(Opcode.CONST_4, 0, 0),
            new BuilderInstruction11x(Opcode.RETURN, 0)
        ), List.of(), List.of());
    }

    private static MethodImplementation replaceBoolean(MethodImplementation body, String anchor) {
        var copy = new MutableMethodImplementation(body);
        var list = copy.getInstructions();
        for (int index = 0; index + 2 < list.size(); index++) {
            if (references(list.get(index), anchor) &&
                references(list.get(index + 1), "DDConfig;->boolean(") &&
                list.get(index + 2).getOpcode() == Opcode.MOVE_RESULT) {
                copy.replaceInstruction(index + 2, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
                return copy;
            }
        }
        throw new IllegalStateException("Missing legacy pause-ad feature check");
    }

    private static MethodImplementation skipAdRegistration(MethodImplementation body) {
        var list = instructions(body);
        int tail = list.size() - 3;
        if (list.get(0).getOpcode() != Opcode.IGET_WIDE ||
            list.get(3).getOpcode() != Opcode.IPUT_WIDE ||
            !references(list.get(tail), "underplayerfeature/a$a;") ||
            list.get(tail + 2).getOpcode() != Opcode.RETURN_OBJECT ||
            list.stream().noneMatch(i -> references(i, "ugc-under-player-ad"))) {
            throw new IllegalStateException("Unexpected UGC ad registration implementation");
        }
        var kept = new ArrayList<>(list.subList(0, 4));
        kept.addAll(list.subList(tail, list.size()));
        return new ImmutableMethodImplementation(body.getRegisterCount(), kept, List.of(), List.of());
    }

    private static MethodImplementation keepLegacyAdCollapsed(MethodImplementation body) {
        var copy = new MutableMethodImplementation(body);
        var list = copy.getInstructions();
        if (list.size() != 3 || list.get(0).getOpcode() != Opcode.CONST_4 ||
            !references(list.get(1), "AndroidUnderPlayerAdService;->h(Z)V")) {
            throw new IllegalStateException("Unexpected under-player visibility implementation");
        }
        copy.replaceInstruction(0, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
        return copy;
    }

    private static byte[] rewrite(File input, String dexName, List<Target> targets) throws Exception {
        var dex = DexFileFactory.loadDexEntry(input, dexName, true, null).getDexFile();
        var pool = new DexPool(dex.getOpcodes());
        var seen = new LinkedHashSet<Target>();
        for (ClassDef cls : dex.getClasses()) {
            var classTargets = targets.stream().filter(t -> t.owner.equals(cls.getType())).toList();
            if (classTargets.isEmpty()) {
                pool.internClass(cls);
                continue;
            }
            var methods = new ArrayList<Method>();
            for (Method m : cls.getMethods()) {
                var target = classTargets.stream().filter(t ->
                    m.getName().equals(t.name) && m.getReturnType().equals(t.returnType) &&
                    (t.parameters == -1 || m.getParameterTypes().size() == t.parameters)).findFirst();
                if (target.isEmpty()) {
                    methods.add(m);
                    continue;
                }
                var patch = target.get();
                if (!seen.add(patch)) throw new IllegalStateException("Ambiguous method: " + m);
                methods.add(new ImmutableMethod(m.getDefiningClass(), m.getName(), m.getParameters(),
                    m.getReturnType(), m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(),
                    patch.apply.apply(m.getImplementation())));
                System.out.println("Patched " + m);
            }
            pool.internClass(new ImmutableClassDef(cls.getType(), cls.getAccessFlags(), cls.getSuperclass(),
                cls.getInterfaces(), cls.getSourceFile(), cls.getAnnotations(), cls.getFields(), methods));
        }
        if (seen.size() != targets.size()) throw new IllegalStateException("Unmatched targets for " + dexName);
        var store = new MemoryDataStore();
        try {
            pool.writeTo(store);
            return store.getData();
        } finally {
            store.close();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Expected the original APK, output APK, helper DEX and manifest");
        var input = new File(args[0]);
        var output = Path.of(args[1]);
        var manifest = Files.readAllBytes(Path.of(args[3]));
        var targets = targets();
        var changedDex = new LinkedHashSet<>(targets.stream().map(Target::dex).toList());
        try (var archive = new ZipFile(input);
             var writer = new ZipOutputStream(Files.newOutputStream(output))) {
            writer.setLevel(3);
            for (var entries = archive.entries(); entries.hasMoreElements();) {
                var original = entries.nextElement();
                var name = original.getName();
                if (name.toUpperCase(Locale.ROOT).matches("META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC))")) continue;
                var entry = new ZipEntry(name);
                entry.setTime(original.getTime());
                entry.setMethod(original.getMethod());
                if (name.equals("AndroidManifest.xml") || changedDex.contains(name)) {
                    var bytes = name.equals("AndroidManifest.xml") ? manifest
                        : rewrite(input, name, targets.stream().filter(t -> t.dex.equals(name)).toList());
                    if (entry.getMethod() == ZipEntry.STORED) {
                        var crc = new CRC32();
                        crc.update(bytes);
                        entry.setSize(bytes.length);
                        entry.setCrc(crc.getValue());
                    }
                    writer.putNextEntry(entry);
                    writer.write(bytes);
                } else {
                    if (entry.getMethod() == ZipEntry.STORED) {
                        entry.setSize(original.getSize());
                        entry.setCrc(original.getCrc());
                    }
                    writer.putNextEntry(entry);
                    try (var data = archive.getInputStream(original)) {
                        data.transferTo(writer);
                    }
                }
                writer.closeEntry();
            }
            if (archive.getEntry("classes39.dex") != null) throw new IllegalStateException("Unexpected extra dex");
            writer.putNextEntry(new ZipEntry("classes39.dex"));
            Files.copy(Path.of(args[2]), writer);
            writer.closeEntry();
        }
    }
}
