import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Matches the obfuscated vanilla 1.8.9 names TagEssentials is written against to the names a CheatBreaker build
 * uses. CheatBreaker renames every class and member, shuffles member order, makes everything public and hides
 * strings and ints, so this only relies on what survives: JDK/library calls, float/double/long constants, folded
 * ints, types and who uses whom. Class and member matches feed each other until nothing new is found.
 *
 * Reads jars only; no client code is loaded or run. See README.md.
 */
public final class CheatBreakerMatcher {
    // ---- model -------------------------------------------------------------------------------------------------

    static final class Member {
        final Cls owner;
        final String name, desc;
        final boolean isStatic, isField, isAbstract;
        final MethodNode node;
        Member match;
        double score, margin;
        // Member keys that reference this one, filled once per side.
        final Set<Member> users = new LinkedHashSet<>();
        List<Object> body = Collections.emptyList();
        // For each member this one references: its position among the references of the same shape.
        final Map<Member, List<Integer>> places = new HashMap<>();
        // Literals just before each use of this member, such as the key code a key binding is created with.
        final List<String> near = new ArrayList<>();

        Member(Cls owner, String name, String desc, int access, boolean isField, MethodNode node) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.isStatic = (access & Opcodes.ACC_STATIC) != 0;
            this.isAbstract = (access & Opcodes.ACC_ABSTRACT) != 0;
            this.isField = isField;
            this.node = node;
        }

        String key() { return name + (isField ? ":" : "") + desc; }
        @Override public String toString() { return owner.name + "." + key(); }
    }

    static final class Cls {
        final String name;
        final ClassNode node;
        final Map<String, Member> fields = new LinkedHashMap<>();
        final Map<String, Member> methods = new LinkedHashMap<>();
        final List<Cls> subs = new ArrayList<>();
        Cls match;
        double score, margin;
        String how = "";

        Cls(ClassNode node) {
            this.node = node;
            this.name = node.name;
            for (FieldNode f : node.fields) {
                Member m = new Member(this, f.name, f.desc, f.access, true, null);
                fields.put(m.key(), m);
            }
            for (MethodNode n : node.methods) {
                Member m = new Member(this, n.name, n.desc, n.access, false, n);
                methods.put(m.key(), m);
            }
        }
        @Override public String toString() { return name; }
    }

    /** A reference from a method body: a member (if it resolves inside the jar), a type, or a literal token. */
    static final class TypeRef {
        final String type;
        final int op;
        TypeRef(int op, String type) { this.op = op; this.type = type; }
    }

    static final class Side {
        final Map<String, Cls> classes = new LinkedHashMap<>();

        void add(byte[] bytes) {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            classes.put(node.name, new Cls(node));
        }

        void link() {
            for (Cls c : classes.values()) {
                Cls sup = classes.get(c.node.superName);
                if (sup != null) sup.subs.add(c);
                for (String itf : c.node.interfaces) {
                    Cls i = classes.get(itf);
                    if (i != null) i.subs.add(c);
                }
            }
            for (Cls c : classes.values()) {
                for (Member m : c.methods.values()) {
                    m.body = readBody(m.node);
                    Map<String, Integer> counts = new HashMap<>();
                    for (int i = 0; i < m.body.size(); i++) {
                        if (!(m.body.get(i) instanceof Member)) continue;
                        Member target = (Member) m.body.get(i);
                        for (int j = i - 1; j >= Math.max(0, i - 6); j--) {
                            Object before = m.body.get(j);
                            if (before instanceof String) target.near.add((String) before);
                            else if (before instanceof Member && ((Member) before).isField == target.isField
                                && jarShape(((Member) before).desc).equals(jarShape(target.desc))) break;
                        }
                        target.users.add(m);
                        int place = counts.merge(target.isField + jarShape(target.desc), 1, Integer::sum);
                        m.places.computeIfAbsent(target, k -> new ArrayList<>()).add(place);
                    }
                }
            }
        }

        String jarShape(String desc) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < desc.length(); i++) {
                char ch = desc.charAt(i);
                if (ch != 'L') { out.append(ch); continue; }
                int end = desc.indexOf(';', i);
                String name = desc.substring(i + 1, end);
                out.append('L').append(classes.containsKey(name) ? "?" : name).append(';');
                i = end;
            }
            return out.toString();
        }

        Member resolve(String owner, String key, boolean field) {
            Deque<String> queue = new ArrayDeque<>();
            Set<String> seen = new HashSet<>();
            queue.add(owner);
            while (!queue.isEmpty()) {
                String next = queue.poll();
                if (next == null || !seen.add(next)) continue;
                Cls c = classes.get(next);
                if (c == null) continue;
                Member m = (field ? c.fields : c.methods).get(key);
                if (m != null) return m;
                if (c.node.superName != null) queue.addFirst(c.node.superName);
                queue.addAll(c.node.interfaces);
            }
            return null;
        }

        /** Walks a method body in order, folding the integer arithmetic the obfuscator hides constants behind. */
        List<Object> readBody(MethodNode node) {
            List<Object> out = new ArrayList<>();
            if (node == null || node.instructions == null) return out;
            ArrayDeque<Integer> ints = new ArrayDeque<>();
            for (AbstractInsnNode insn = node.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                int op = insn.getOpcode();
                if (op < 0) continue;
                Integer value = intConstant(insn);
                if (value != null) { ints.addLast(value); continue; }
                if (ints.size() >= 2 && isIntArithmetic(op)) {
                    int b = ints.removeLast(), a = ints.removeLast();
                    Integer folded = fold(op, a, b);
                    if (folded != null) { ints.addLast(folded); continue; }
                }
                // A constant array index is usually a slot in the obfuscator's string tables, not a real literal.
                if (op == Opcodes.AALOAD && !ints.isEmpty()) ints.removeLast();
                while (!ints.isEmpty()) {
                    int v = ints.removeFirst();
                    if (v > 5 || v < -1) out.add("i" + v);
                }
                if (insn instanceof MethodInsnNode) {
                    MethodInsnNode m = (MethodInsnNode) insn;
                    Member target = resolve(m.owner, m.name + m.desc, false);
                    if (target != null) out.add(target);
                    else if (!m.owner.startsWith("[")) out.add(new TypeRefCall(m.owner, m.name, m.desc));
                } else if (insn instanceof FieldInsnNode) {
                    FieldInsnNode f = (FieldInsnNode) insn;
                    Member target = resolve(f.owner, f.name + ":" + f.desc, true);
                    if (target != null) out.add(target);
                    else out.add(new TypeRefCall(f.owner, f.name, f.desc));
                } else if (insn instanceof TypeInsnNode) {
                    out.add(new TypeRef(op, ((TypeInsnNode) insn).desc));
                } else if (insn instanceof LdcInsnNode) {
                    Object c = ((LdcInsnNode) insn).cst;
                    if (c instanceof Float) { float v = (Float) c; out.add("f" + v); }
                    else if (c instanceof Double) out.add("d" + c);
                    else if (c instanceof Long) out.add("l" + c);
                    else if (c instanceof Type && ((Type) c).getSort() == Type.OBJECT)
                        out.add(new TypeRef(op, ((Type) c).getInternalName()));
                } else if (insn instanceof InvokeDynamicInsnNode) {
                    for (Object arg : ((InvokeDynamicInsnNode) insn).bsmArgs) {
                        if (!(arg instanceof Handle)) continue;
                        Handle h = (Handle) arg;
                        Member target = resolve(h.getOwner(), h.getName() + h.getDesc(), false);
                        if (target != null) out.add(target);
                    }
                }
            }
            return out;
        }
    }

    /** A call or field access outside the jar; its descriptor can still mention jar types. */
    static final class TypeRefCall {
        final String owner, name, desc;
        TypeRefCall(String owner, String name, String desc) { this.owner = owner; this.name = name; this.desc = desc; }
    }

    static Integer intConstant(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return ((IntInsnNode) insn).operand;
        if (insn instanceof LdcInsnNode && ((LdcInsnNode) insn).cst instanceof Integer)
            return (Integer) ((LdcInsnNode) insn).cst;
        return null;
    }

    static boolean isIntArithmetic(int op) {
        return op == Opcodes.IAND || op == Opcodes.IOR || op == Opcodes.IXOR || op == Opcodes.IADD
            || op == Opcodes.ISUB || op == Opcodes.ISHL || op == Opcodes.ISHR || op == Opcodes.IUSHR
            || op == Opcodes.IMUL;
    }

    static Integer fold(int op, int a, int b) {
        switch (op) {
            case Opcodes.IAND: return a & b;
            case Opcodes.IOR: return a | b;
            case Opcodes.IXOR: return a ^ b;
            case Opcodes.IADD: return a + b;
            case Opcodes.ISUB: return a - b;
            case Opcodes.ISHL: return a << b;
            case Opcodes.ISHR: return a >> b;
            case Opcodes.IUSHR: return a >>> b;
            case Opcodes.IMUL: return a * b;
            default: return null;
        }
    }

    // ---- canonical tokens: matched names read the same on both sides, unmatched ones are wildcards ---------------

    final Side vanilla, client;

    CheatBreakerMatcher(Side vanilla, Side client) {
        this.vanilla = vanilla;
        this.client = client;
    }

    String typeToken(Side side, String internalName) {
        Cls c = side.classes.get(internalName);
        if (c == null) return internalName;
        if (c.match == null) return "?";
        return "@" + (side == vanilla ? c.name : c.match.name);
    }

    String descToken(Side side, String desc) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < desc.length(); i++) {
            char ch = desc.charAt(i);
            if (ch != 'L') { out.append(ch); continue; }
            int end = desc.indexOf(';', i);
            out.append('L').append(typeToken(side, desc.substring(i + 1, end))).append(';');
            i = end;
        }
        return out.toString();
    }

    String memberToken(Side side, Member m) {
        if (m.match != null) return "#" + (side == vanilla ? m : m.match);
        return null;
    }

    static void add(Map<String, Integer> bag, String token) { bag.merge(token, 1, Integer::sum); }

    void bodyTokens(Side side, Member m, Map<String, Integer> bag) {
        for (Object o : m.body) {
            if (o instanceof String) add(bag, (String) o);
            else if (o instanceof TypeRef) {
                TypeRef t = (TypeRef) o;
                String name = t.type.startsWith("[") ? descToken(side, t.type) : typeToken(side, t.type);
                add(bag, "t" + t.op + name);
            } else if (o instanceof TypeRefCall) {
                TypeRefCall c = (TypeRefCall) o;
                add(bag, "x" + c.owner + "." + c.name + descToken(side, c.desc));
            } else {
                Member r = (Member) o;
                String token = memberToken(side, r);
                if (token != null) add(bag, token);
                add(bag, (r.isField ? "rf" : "rm") + typeToken(side, r.owner.name) + descToken(side, r.desc));
            }
        }
    }

    Map<String, Integer> memberBag(Side side, Member m) {
        Map<String, Integer> bag = new HashMap<>();
        add(bag, "D" + descToken(side, m.desc));
        if (!m.isField) bodyTokens(side, m, bag);
        for (String literal : m.near) add(bag, "n" + literal);
        for (Member user : m.users) {
            String token = memberToken(side, user);
            if (token != null) {
                add(bag, "u" + token);
                // Where in the user it appears tells symmetrical members apart (motionX from motionZ).
                for (int place : user.places.getOrDefault(m, Collections.emptyList())) add(bag, "p" + token + "@" + place);
            }
            else add(bag, "uo" + typeToken(side, user.owner.name));
        }
        return bag;
    }

    Map<String, Integer> classBag(Side side, Cls c) {
        Map<String, Integer> bag = new HashMap<>();
        add(bag, "S" + typeToken(side, c.node.superName));
        for (String itf : c.node.interfaces) add(bag, "I" + typeToken(side, itf));
        add(bag, "K" + ((c.node.access & Opcodes.ACC_INTERFACE) != 0) + ((c.node.access & Opcodes.ACC_ENUM) != 0
            || "java/lang/Enum".equals(c.node.superName)));
        for (Cls sub : c.subs) add(bag, "s" + typeToken(side, sub.name));
        for (Member f : c.fields.values()) {
            add(bag, "F" + f.isStatic + descToken(side, f.desc));
            for (Member user : f.users) if (user.owner != c) add(bag, "c" + typeToken(side, user.owner.name));
        }
        for (Member m : c.methods.values()) {
            add(bag, "M" + m.isStatic + (isSpecial(m) || isLibraryOverride(m) ? m.name : "") + descToken(side, m.desc));
            bodyTokens(side, m, bag);
            for (Member user : m.users) if (user.owner != c) add(bag, "c" + typeToken(side, user.owner.name));
        }
        return bag;
    }

    static boolean isSpecial(Member m) { return m.name.startsWith("<"); }

    /** Readable method names are ones the obfuscator had to keep because a JDK or library type declares them. */
    static boolean isLibraryOverride(Member m) { return !m.isField && !isSpecial(m) && !RANDOM_NAME.matcher(m.name).matches(); }

    static final java.util.regex.Pattern RANDOM_NAME = java.util.regex.Pattern.compile("[Il]{8,}|[a-zA-Z]{1,2}");

    // ---- similarity --------------------------------------------------------------------------------------------

    static double similarity(Map<String, Integer> a, Map<String, Integer> b, Map<String, Double> weight, double fallback) {
        double shared = 0, total = 0;
        for (Map.Entry<String, Integer> e : a.entrySet()) {
            double w = weight.getOrDefault(e.getKey(), fallback);
            int other = b.getOrDefault(e.getKey(), 0);
            shared += w * Math.min(e.getValue(), other);
            total += w * Math.max(e.getValue(), other);
        }
        for (Map.Entry<String, Integer> e : b.entrySet()) {
            if (!a.containsKey(e.getKey())) total += weight.getOrDefault(e.getKey(), fallback) * e.getValue();
        }
        return total == 0 ? 0 : shared / total;
    }

    static Map<String, Double> weights(Collection<Map<String, Integer>> left, Collection<Map<String, Integer>> right) {
        Map<String, Integer> df = new HashMap<>();
        for (Map<String, Integer> bag : left) for (String t : bag.keySet()) df.merge(t, 1, Integer::sum);
        for (Map<String, Integer> bag : right) for (String t : bag.keySet()) df.merge(t, 1, Integer::sum);
        double n = left.size() + right.size();
        Map<String, Double> out = new HashMap<>();
        for (Map.Entry<String, Integer> e : df.entrySet()) out.put(e.getKey(), Math.log(1 + n / e.getValue()));
        return out;
    }

    void pair(Cls v, Cls c, double score, double margin, String how) {
        v.match = c; c.match = v;
        v.score = score; v.margin = margin; v.how = how;
    }

    void pair(Member v, Member c, double score, double margin) {
        v.match = c; c.match = v;
        v.score = score; v.margin = margin;
    }

    int matchClasses(double minScore, double minMargin) {
        Map<Cls, Map<String, Integer>> left = new LinkedHashMap<>(), right = new LinkedHashMap<>();
        for (Cls c : vanilla.classes.values()) left.put(c, classBag(vanilla, c));
        for (Cls c : client.classes.values()) right.put(c, classBag(client, c));
        Map<String, Double> weight = weights(left.values(), right.values());
        List<Cls> openLeft = left.keySet().stream().filter(c -> c.match == null).collect(Collectors.toList());
        List<Cls> openRight = right.keySet().stream().filter(c -> c.match == null).collect(Collectors.toList());
        Map<String, List<Cls>> index = new HashMap<>();
        for (Cls c : openRight) for (String t : right.get(c).keySet()) index.computeIfAbsent(t, k -> new ArrayList<>()).add(c);

        Map<Cls, double[]> bestLeft = new HashMap<>();
        Map<Cls, Cls> pickLeft = new HashMap<>();
        Map<Cls, double[]> bestRight = new HashMap<>();
        Map<Cls, Cls> pickRight = new HashMap<>();
        Map<Cls, Map<Cls, Double>> scores = openLeft.parallelStream().collect(Collectors.toConcurrentMap(v -> v, v -> {
            Map<Cls, Double> votes = new HashMap<>();
            for (String t : left.get(v).keySet()) {
                List<Cls> hits = index.get(t);
                if (hits == null || hits.size() > 500) continue;
                double w = weight.get(t);
                for (Cls c : hits) votes.merge(c, w, Double::sum);
            }
            Map<Cls, Double> top = new HashMap<>();
            votes.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).limit(40)
                .forEach(e -> top.put(e.getKey(), similarity(left.get(v), right.get(e.getKey()), weight, 1)));
            return top;
        }));
        for (Cls v : openLeft) for (Map.Entry<Cls, Double> e : scores.get(v).entrySet()) {
            offer(bestLeft, pickLeft, v, e.getKey(), e.getValue());
            offer(bestRight, pickRight, e.getKey(), v, e.getValue());
        }
        int found = 0;
        for (Cls v : openLeft) {
            Cls c = pickLeft.get(v);
            if (c == null || pickRight.get(c) != v) continue;
            double[] l = bestLeft.get(v), r = bestRight.get(c);
            double margin = l[0] - Math.max(l[1], r[1]);
            if (l[0] < minScore || margin < minMargin) continue;
            pair(v, c, l[0], margin, "similar");
            found++;
        }
        return found;
    }

    static <K, T> void offer(Map<K, double[]> best, Map<K, T> pick, K key, T value, double score) {
        double[] b = best.computeIfAbsent(key, k -> new double[] { -1, 0 });
        if (score > b[0]) { b[1] = Math.max(b[0], 0); b[0] = score; pick.put(key, value); }
        else if (score > b[1]) b[1] = score;
    }

    // ---- members ----------------------------------------------------------------------------------------------

    int matchMembers(double minScore, double minMargin) {
        int found = 0;
        for (Cls v : vanilla.classes.values()) {
            if (v.match == null) continue;
            found += matchMembers(v.fields.values(), v.match.fields.values(), minScore, minMargin);
            found += matchMembers(v.methods.values(), v.match.methods.values(), minScore, minMargin);
        }
        return found;
    }

    int matchMembers(Collection<Member> left, Collection<Member> right, double minScore, double minMargin) {
        // Same static-ness and same descriptor shape are required; the rest is scored.
        Map<String, List<Member>> groupsLeft = group(vanilla, left), groupsRight = group(client, right);
        int found = 0;
        for (Map.Entry<String, List<Member>> e : groupsLeft.entrySet()) {
            List<Member> l = e.getValue(), r = groupsRight.get(e.getKey());
            if (r == null) continue;
            List<Map<String, Integer>> lb = new ArrayList<>(), rb = new ArrayList<>();
            for (Member m : l) lb.add(memberBag(vanilla, m));
            for (Member m : r) rb.add(memberBag(client, m));
            Map<String, Double> weight = weights(lb, rb);
            Map<Member, double[]> bestL = new HashMap<>(), bestR = new HashMap<>();
            Map<Member, Member> pickL = new HashMap<>(), pickR = new HashMap<>();
            for (int i = 0; i < l.size(); i++) for (int j = 0; j < r.size(); j++) {
                double s = similarity(lb.get(i), rb.get(j), weight, 1);
                offer(bestL, pickL, l.get(i), r.get(j), s);
                offer(bestR, pickR, r.get(j), l.get(i), s);
            }
            for (Member m : l) {
                Member c = pickL.get(m);
                if (c == null || pickR.get(c) != m || m.match != null || c.match != null) continue;
                double[] bl = bestL.get(m), br = bestR.get(c);
                double margin = l.size() == 1 && r.size() == 1 ? 1 : bl[0] - Math.max(bl[1], br[1]);
                if (bl[0] < minScore || margin < minMargin) continue;
                // A wildcard descriptor must not pair types already known to differ.
                if (!descriptorsAgree(m.desc, c.desc)) continue;
                pair(m, c, bl[0], margin);
                found++;
            }
        }
        return found;
    }

    Map<String, List<Member>> group(Side side, Collection<Member> members) {
        Map<String, List<Member>> out = new LinkedHashMap<>();
        for (Member m : members) {
            if (m.match != null) continue;
            String key = m.isStatic + " " + (isSpecial(m) ? m.name : "") + shape(side, m.desc);
            out.computeIfAbsent(key, k -> new ArrayList<>()).add(m);
        }
        return out;
    }

    static String shape(Side side, String desc) { return side.jarShape(desc); }

    boolean descriptorsAgree(String v, String c) {
        List<String> left = jarTypes(v), right = jarTypes(c);
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            Cls l = vanilla.classes.get(left.get(i)), r = client.classes.get(right.get(i));
            if (l == null && r == null) { if (!left.get(i).equals(right.get(i))) return false; continue; }
            if (l == null || r == null) return false;
            if (l.match != null ? l.match != r : r.match != null) return false;
        }
        return true;
    }

    static List<String> jarTypes(String desc) {
        List<String> out = new ArrayList<>();
        for (int i = desc.indexOf('L'); i >= 0; i = desc.indexOf('L', desc.indexOf(';', i))) {
            out.add(desc.substring(i + 1, desc.indexOf(';', i)));
        }
        return out;
    }

    // ---- propagation ------------------------------------------------------------------------------------------

    /** Overrides share their name, and matched members' types must correspond: both vote for new class pairs. */
    int propagate() {
        int found = 0;
        for (Cls v : vanilla.classes.values()) {
            if (v.match == null) continue;
            for (Member m : v.methods.values()) {
                if (m.match == null || m.isStatic || isSpecial(m)) continue;
                found += propagateOverride(v.subs, m);
            }
        }
        Map<Cls, Map<Cls, Double>> votes = new HashMap<>();
        for (Cls v : vanilla.classes.values()) {
            if (v.match == null) continue;
            vote(votes, v.node.superName, v.match.node.superName, 4);
            for (Collection<Member> members : Arrays.asList(v.fields.values(), v.methods.values())) {
                for (Member m : members) {
                    if (m.match == null) continue;
                    List<String> l = jarTypes(m.desc), r = jarTypes(m.match.desc);
                    for (int i = 0; i < l.size() && i < r.size(); i++) vote(votes, l.get(i), r.get(i), 2);
                    voteBody(votes, m);
                }
            }
        }
        Map<Cls, Map<Cls, Double>> reverse = new HashMap<>();
        votes.forEach((v, to) -> to.forEach((c, w) -> reverse.computeIfAbsent(c, k -> new HashMap<>()).put(v, w)));
        for (Map.Entry<Cls, Map<Cls, Double>> e : votes.entrySet()) {
            Cls v = e.getKey(), c = best(e.getValue());
            if (v.match != null || c == null || c.match != null || best(reverse.get(c)) != v) continue;
            if (!compatible(v, c)) continue;
            double top = e.getValue().get(c), sum = Math.max(total(e.getValue()), total(reverse.get(c)));
            if (top < 2 || top / sum < 0.7) continue;
            pair(v, c, top / sum, top / sum, "votes");
            found++;
        }
        return found;
    }

    int propagateOverride(List<Cls> subs, Member base) {
        int found = 0;
        for (Cls sub : subs) {
            Member v = sub.methods.get(base.key());
            if (v != null && v.match == null && sub.match != null) {
                for (Member c : sub.match.methods.values()) {
                    if (c.match == null && c.name.equals(base.match.name) && descriptorsAgree(v.desc, c.desc)
                        && shape(vanilla, v.desc).equals(shape(client, c.desc)) && c.desc.equals(base.match.desc)) {
                        pair(v, c, 1, 1);
                        found++;
                        break;
                    }
                }
            }
            found += propagateOverride(sub.subs, base);
        }
        return found;
    }

    void vote(Map<Cls, Map<Cls, Double>> votes, String left, String right, double weight) {
        Cls v = vanilla.classes.get(left), c = client.classes.get(right);
        if (v != null && c != null) votes.computeIfAbsent(v, k -> new HashMap<>()).merge(c, weight, Double::sum);
    }

    /** Aligns two matched bodies on the tokens they share and lets what sits between equal anchors vote. */
    void voteBody(Map<Cls, Map<Cls, Double>> votes, Member m) {
        List<Object> l = m.body, r = m.match.body;
        if (l.isEmpty() || r.isEmpty() || l.size() != r.size()) return;
        for (int i = 0; i < l.size(); i++) {
            Object a = l.get(i), b = r.get(i);
            if (a instanceof TypeRef && b instanceof TypeRef && ((TypeRef) a).op == ((TypeRef) b).op)
                vote(votes, ((TypeRef) a).type, ((TypeRef) b).type, 1);
            else if (a instanceof Member && b instanceof Member && ((Member) a).isField == ((Member) b).isField)
                vote(votes, ((Member) a).owner.name, ((Member) b).owner.name, 1);
        }
    }

    static Cls best(Map<Cls, Double> votes) {
        return votes == null ? null : votes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    static double total(Map<Cls, Double> votes) { return votes.values().stream().mapToDouble(d -> d).sum(); }

    boolean compatible(Cls v, Cls c) {
        int mask = Opcodes.ACC_INTERFACE;
        if ((v.node.access & mask) != (c.node.access & mask)) return false;
        Cls vs = vanilla.classes.get(v.node.superName), cs = client.classes.get(c.node.superName);
        if (vs == null && cs == null) return v.node.superName.equals(c.node.superName);
        return true;
    }

    void run() {
        double[][] schedule = { { .55, .12 }, { .45, .1 }, { .4, .08 }, { .3, .06 }, { .25, .05 }, { .2, .04 }, { .15, .03 } };
        for (double[] step : schedule) {
            for (int round = 0; round < 6; round++) {
                int classes = matchClasses(step[0], step[1]);
                int members = matchMembers(step[0], step[1]), spread = 0;
                for (int i = 0, n; i < 10 && (n = propagate() + matchMembers(step[0], step[1])) > 0; i++) spread += n;
                System.err.printf("min=%.2f round=%d classes+%d members+%d spread+%d%n", step[0], round, classes, members, spread);
                if (classes + members + spread < 5) break;
            }
        }
    }

    // ---- input and output --------------------------------------------------------------------------------------

    static Side load(boolean defaultPackageOnly, Path... jars) throws Exception {
        Side side = new Side();
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (ZipEntry entry : Collections.list(zip.entries())) {
                    String name = entry.getName();
                    if (!name.endsWith(".class")) continue;
                    if (defaultPackageOnly && name.contains("/") && !name.startsWith("net/minecraft/")) continue;
                    try (InputStream in = zip.getInputStream(entry)) { side.add(in.readAllBytes()); }
                }
            }
        }
        side.link();
        return side;
    }

    void write(Path out) throws Exception {
        List<String> lines = new ArrayList<>();
        for (Cls v : vanilla.classes.values()) {
            if (v.match == null) continue;
            lines.add(String.format(Locale.ROOT, "CLASS\t%s\t%s\t%.3f\t%.3f\t%s\t%s", v.name, v.match.name, v.score, v.margin, v.how, v.node.superName));
            for (Member m : v.fields.values()) if (m.match != null)
                lines.add(String.format(Locale.ROOT, "FIELD\t%s\t%s\t%s\t%s\t%s\t%.3f\t%.3f", v.name, m.name, m.desc, m.match.name, m.match.desc, m.score, m.margin));
            for (Member m : v.methods.values()) if (m.match != null && !isSpecial(m))
                lines.add(String.format(Locale.ROOT, "METHOD\t%s\t%s\t%s\t%s\t%s\t%.3f\t%.3f", v.name, m.name, m.desc, m.match.name, m.match.desc, m.score, m.margin));
            for (Collection<Member> members : Arrays.asList(v.fields.values(), v.methods.values()))
                for (Member m : members) if (m.match == null && !isSpecial(m))
                    lines.add(String.join("\t", "UNMATCHED", v.name, m.name, m.desc));
        }
        Files.write(out, lines, StandardCharsets.UTF_8);
    }

    void summary() {
        long classes = vanilla.classes.values().stream().filter(c -> c.match != null).count();
        long members = vanilla.classes.values().stream().filter(c -> c.match != null)
            .mapToLong(c -> c.fields.size() + c.methods.size()).sum();
        long matched = vanilla.classes.values().stream().flatMap(c -> java.util.stream.Stream.concat(
            c.fields.values().stream(), c.methods.values().stream())).filter(m -> m.match != null).count();
        System.out.printf("classes matched %d of %d, members of matched classes %d of %d%n",
            classes, vanilla.classes.size(), matched, members);
    }

    // ---- self-test: disguise a jar with known names the way CheatBreaker does, then count right and wrong matches --

    static Side disguise(Side source, long seed, Map<String, String> classTruth, Map<String, String> memberTruth) {
        Random random = new Random(seed);
        List<String> names = new ArrayList<>(source.classes.keySet());
        for (int i = 0; i < names.size(); i++) classTruth.put(names.get(i), randomName(random));
        // Overrides must keep one name, so rename by (name, descriptor) across the jar; library names stay.
        Map<String, String> methodNames = new HashMap<>();
        Remapper remapper = new Remapper() {
            @Override public String map(String name) { return classTruth.getOrDefault(name, name); }
            @Override public String mapMethodName(String owner, String name, String desc) {
                if (!RANDOM_NAME.matcher(name).matches() || !source.classes.containsKey(owner)) return name;
                return methodNames.computeIfAbsent(name + desc, k -> randomName(random));
            }
            @Override public String mapFieldName(String owner, String name, String desc) {
                Member f = source.resolve(owner, name + ":" + desc, true);
                return f == null ? name : memberTruth.computeIfAbsent(f.toString(), k -> randomName(random));
            }
        };
        Side out = new Side();
        List<byte[]> classes = new ArrayList<>();
        for (Cls c : source.classes.values()) {
            for (Member m : c.methods.values())
                memberTruth.put(m.toString(), remapper.mapMethodName(c.name, m.name, m.desc));
            ClassNode copy = new ClassNode();
            c.node.accept(new ClassRemapper(copy, remapper));
            Collections.shuffle(copy.fields, random);
            Collections.shuffle(copy.methods, random);
            for (FieldNode f : copy.fields) f.access = f.access & Opcodes.ACC_STATIC | Opcodes.ACC_PUBLIC;
            for (MethodNode m : copy.methods) m.access = m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE) | Opcodes.ACC_PUBLIC;
            ClassWriter writer = new ClassWriter(0);
            copy.accept(writer);
            classes.add(writer.toByteArray());
        }
        Collections.shuffle(classes, random);
        for (byte[] bytes : classes) out.add(bytes);
        out.link();
        return out;
    }

    static String randomName(Random random) {
        StringBuilder out = new StringBuilder("Il");
        while (out.length() < 25) out.append(random.nextBoolean() ? 'I' : 'l');
        return out.toString();
    }

    void grade(Map<String, String> classTruth, Map<String, String> memberTruth) {
        int right = 0, wrong = 0, missing = 0, memberRight = 0, memberWrong = 0, memberMissing = 0;
        for (Cls v : vanilla.classes.values()) {
            String truth = classTruth.get(v.name);
            if (truth == null) continue;
            if (v.match == null) { missing++; continue; }
            if (!v.match.name.equals(truth)) { wrong++; System.out.println("wrong class " + v + " " + v.how + " " + v.score); continue; }
            right++;
            for (Collection<Member> members : Arrays.asList(v.fields.values(), v.methods.values())) for (Member m : members) {
                String expected = memberTruth.get(m.toString());
                if (expected == null || isSpecial(m)) continue;
                if (m.match == null) memberMissing++;
                else if (m.match.name.equals(expected)) memberRight++;
                else memberWrong++;
            }
        }
        System.out.printf("self-test classes right=%d wrong=%d missing=%d; members right=%d wrong=%d missing=%d%n",
            right, wrong, missing, memberRight, memberWrong, memberMissing);
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 3 && args[0].equals("match")) {
            // match <out.tsv> <client.patch> <vanilla.jar> [overlay.jar]
            Path[] reference = Arrays.stream(args, 3, args.length).map(Paths::get).toArray(Path[]::new);
            CheatBreakerMatcher matcher = new CheatBreakerMatcher(load(true, reference), load(false, Paths.get(args[2])));
            matcher.run();
            matcher.summary();
            matcher.write(Paths.get(args[1]));
        } else if (args.length >= 3 && args[0].equals("selftest")) {
            // selftest <vanilla.jar> <overlay.jar>: match vanilla against a disguised vanilla+overlay
            Map<String, String> classTruth = new HashMap<>(), memberTruth = new HashMap<>();
            Side disguised = disguise(load(true, Paths.get(args[1]), Paths.get(args[2])), 7, classTruth, memberTruth);
            CheatBreakerMatcher matcher = new CheatBreakerMatcher(load(true, Paths.get(args[1])), disguised);
            matcher.run();
            matcher.summary();
            matcher.grade(classTruth, memberTruth);
        } else {
            System.err.println("usage: match <out.tsv> <client.patch> <vanilla.jar> [overlay.jar]\n"
                + "       selftest <vanilla.jar> <overlay.jar>");
            System.exit(2);
        }
    }
}
