package dev.rikka.tools.refine;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Zero-allocation JVM constant-pool UTF-8 pre-filter backed by a compact alphabet-compressed
 * Aho-Corasick automaton.
 *
 * <p>Every type reference in a JVM {@code .class} file (superclass, interfaces, descriptors,
 * generic signatures, bytecode instructions, annotations, stack map frames, inner classes, etc.)
 * must appear inside at least one {@code CONSTANT_Utf8_info} entry in the constant pool.
 * Scanning only {@code CONSTANT_Utf8_info} entries lets untouched classes bypass ASM completely
 * with zero false negatives.
 */
final class ConstantPoolMatcher {
    private static final int CLASS_FILE_MAGIC = 0xCAFEBABE;
    private static final int MAX_TABLE_INTS = 2_000_000; // ~8 MB cap

    private final int[] byteToSymbol;
    private final int alphabetSize;
    private final int[] transitions;
    private final boolean[] terminal;
    private final int minPatternLen;
    private final boolean alwaysMatch;

    private ConstantPoolMatcher(
            final int[] byteToSymbol,
            final int alphabetSize,
            final int[] transitions,
            final boolean[] terminal,
            final int minPatternLen,
            final boolean alwaysMatch
    ) {
        this.byteToSymbol = byteToSymbol;
        this.alphabetSize = alphabetSize;
        this.transitions = transitions;
        this.terminal = terminal;
        this.minPatternLen = minPatternLen;
        this.alwaysMatch = alwaysMatch;
    }

    static ConstantPoolMatcher compile(final Collection<String> internalClassNames) {
        if (internalClassNames == null || internalClassNames.isEmpty()) {
            return new ConstantPoolMatcher(null, 0, null, null, Integer.MAX_VALUE, false);
        }

        final List<byte[]> patterns = new ArrayList<>(internalClassNames.size());
        final int[] byteToSymbol = new int[256];
        Arrays.fill(byteToSymbol, -1);
        int alphabetSize = 0;
        int minLen = Integer.MAX_VALUE;
        int maxPossibleStates = 1;

        for (final String name : internalClassNames) {
            if (name == null || name.isEmpty()) {
                continue;
            }
            final byte[] utf8 = toModifiedUtf8(name);
            patterns.add(utf8);
            if (utf8.length < minLen) {
                minLen = utf8.length;
            }
            maxPossibleStates += utf8.length;
            for (final byte b : utf8) {
                final int unsigned = b & 0xFF;
                if (byteToSymbol[unsigned] == -1) {
                    byteToSymbol[unsigned] = alphabetSize++;
                }
            }
        }

        if (patterns.isEmpty()) {
            return new ConstantPoolMatcher(null, 0, null, null, Integer.MAX_VALUE, false);
        }

        // Guard against pathological stub counts producing huge dense transition tables.
        if ((long) maxPossibleStates * alphabetSize > MAX_TABLE_INTS) {
            return new ConstantPoolMatcher(null, 0, null, null, minLen, true);
        }

        // Build trie
        int[] transitions = new int[Math.min(maxPossibleStates, 256) * alphabetSize];
        Arrays.fill(transitions, -1);
        boolean[] terminal = new boolean[Math.min(maxPossibleStates, 256)];
        int stateCount = 1;

        for (final byte[] pattern : patterns) {
            int state = 0;
            for (final byte b : pattern) {
                final int sym = byteToSymbol[b & 0xFF];
                final int idx = state * alphabetSize + sym;
                int next = transitions[idx];
                if (next == -1) {
                    next = stateCount++;
                    if (stateCount > terminal.length) {
                        final int newCap = Math.min(maxPossibleStates, Math.max(stateCount, terminal.length * 2));
                        final int oldLen = transitions.length;
                        transitions = Arrays.copyOf(transitions, newCap * alphabetSize);
                        Arrays.fill(transitions, oldLen, transitions.length, -1);
                        terminal = Arrays.copyOf(terminal, newCap);
                    }
                    transitions[idx] = next;
                }
                state = next;
            }
            terminal[state] = true;
        }

        // Trim arrays to exact stateCount
        transitions = Arrays.copyOf(transitions, stateCount * alphabetSize);
        terminal = Arrays.copyOf(terminal, stateCount);

        // Build Aho-Corasick failure links and complete DFA goto table
        final int[] fail = new int[stateCount];
        final ArrayDeque<Integer> queue = new ArrayDeque<>();

        for (int sym = 0; sym < alphabetSize; sym++) {
            final int next = transitions[sym];
            if (next != -1) {
                fail[next] = 0;
                queue.add(next);
            } else {
                transitions[sym] = 0;
            }
        }

        while (!queue.isEmpty()) {
            final int state = queue.poll();
            final int stateOffset = state * alphabetSize;
            final int failOffset = fail[state] * alphabetSize;
            for (int sym = 0; sym < alphabetSize; sym++) {
                final int next = transitions[stateOffset + sym];
                if (next != -1) {
                    final int f = transitions[failOffset + sym];
                    fail[next] = f;
                    if (terminal[f]) {
                        terminal[next] = true;
                    }
                    queue.add(next);
                } else {
                    transitions[stateOffset + sym] = transitions[failOffset + sym];
                }
            }
        }

        return new ConstantPoolMatcher(byteToSymbol, alphabetSize, transitions, terminal, minLen, false);
    }

    /**
     * Returns {@code true} if the class file's constant pool contains any UTF-8 entry matching
     * a tracked internal class name, or conservatively returns {@code true} if the class file
     * uses an unrecognized constant pool tag.
     */
    boolean mayReferenceAny(final byte[] classBytes) {
        if (alwaysMatch) {
            return true;
        }
        if (transitions == null || classBytes == null || classBytes.length < 10) {
            return false;
        }

        final int magic = ((classBytes[0] & 0xFF) << 24)
                | ((classBytes[1] & 0xFF) << 16)
                | ((classBytes[2] & 0xFF) << 8)
                | (classBytes[3] & 0xFF);
        if (magic != CLASS_FILE_MAGIC) {
            return false;
        }

        final int cpCount = readU2(classBytes, 8);
        int pos = 10;
        final int limit = classBytes.length;

        for (int i = 1; i < cpCount; i++) {
            if (pos >= limit) {
                return true;
            }
            final int tag = classBytes[pos++] & 0xFF;
            switch (tag) {
                case 1: { // CONSTANT_Utf8
                    if (pos + 2 > limit) {
                        return true;
                    }
                    final int len = readU2(classBytes, pos);
                    pos += 2;
                    if (pos + len > limit) {
                        return true;
                    }
                    if (len >= minPatternLen && matchesSlice(classBytes, pos, pos + len)) {
                        return true;
                    }
                    pos += len;
                    break;
                }
                case 3: // CONSTANT_Integer
                case 4: // CONSTANT_Float
                case 9: // CONSTANT_Fieldref
                case 10: // CONSTANT_Methodref
                case 11: // CONSTANT_InterfaceMethodref
                case 12: // CONSTANT_NameAndType
                case 17: // CONSTANT_Dynamic
                case 18: // CONSTANT_InvokeDynamic
                    pos += 4;
                    break;
                case 5: // CONSTANT_Long
                case 6: // CONSTANT_Double
                    pos += 8;
                    i++; // 8-byte constants take two constant pool entries
                    break;
                case 7: // CONSTANT_Class
                case 8: // CONSTANT_String
                case 16: // CONSTANT_MethodType
                case 19: // CONSTANT_Module
                case 20: // CONSTANT_Package
                    pos += 2;
                    break;
                case 15: // CONSTANT_MethodHandle
                    pos += 3;
                    break;
                default:
                    // Unknown future constant pool tag: fall back conservatively to ASM.
                    return true;
            }
        }

        return false;
    }

    private boolean matchesSlice(final byte[] bytes, final int start, final int end) {
        int state = 0;
        final int[] map = byteToSymbol;
        final int[] trans = transitions;
        final boolean[] term = terminal;
        final int sigma = alphabetSize;

        for (int i = start; i < end; i++) {
            final int sym = map[bytes[i] & 0xFF];
            if (sym < 0) {
                state = 0;
            } else {
                state = trans[state * sigma + sym];
                if (term[state]) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int readU2(final byte[] bytes, final int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    /**
     * Encodes a string into JVM Modified UTF-8 bytes (matching {@code CONSTANT_Utf8_info}).
     */
    static byte[] toModifiedUtf8(final String s) {
        boolean pureAscii = true;
        final int len = s.length();
        for (int i = 0; i < len; i++) {
            final char c = s.charAt(i);
            if (c == 0 || c >= 0x80) {
                pureAscii = false;
                break;
            }
        }
        if (pureAscii) {
            return s.getBytes(StandardCharsets.US_ASCII);
        }

        int byteLen = 0;
        for (int i = 0; i < len; i++) {
            final char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                byteLen++;
            } else if (c > 0x07FF) {
                byteLen += 3;
            } else {
                byteLen += 2;
            }
        }

        final byte[] out = new byte[byteLen];
        int p = 0;
        for (int i = 0; i < len; i++) {
            final char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                out[p++] = (byte) c;
            } else if (c > 0x07FF) {
                out[p++] = (byte) (0xE0 | ((c >> 12) & 0x0F));
                out[p++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                out[p++] = (byte) (0x80 | (c & 0x3F));
            } else {
                out[p++] = (byte) (0xC0 | ((c >> 6) & 0x1F));
                out[p++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        return out;
    }
}
