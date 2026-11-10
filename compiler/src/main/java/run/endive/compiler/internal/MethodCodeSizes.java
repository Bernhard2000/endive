package run.endive.compiler.internal;

import java.util.LinkedHashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;

/** Reads final Code.code_length, after ASM has resolved switches, constants and wide jumps. */
final class MethodCodeSizes {
    private MethodCodeSizes() {}

    static Map<String, Integer> read(byte[] bytes) {
        var reader = new ClassReader(bytes);
        var chars = new char[reader.getMaxStringLength()];
        int offset = reader.header + 6;
        int interfaces = reader.readUnsignedShort(offset);
        offset += 2 + 2 * interfaces;
        int fields = reader.readUnsignedShort(offset);
        offset += 2;
        for (int i = 0; i < fields; i++) {
            offset = skipMember(reader, offset);
        }
        int methods = reader.readUnsignedShort(offset);
        offset += 2;
        var sizes = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < methods; i++) {
            String name = reader.readUTF8(offset + 2, chars);
            int attributes = reader.readUnsignedShort(offset + 6);
            offset += 8;
            for (int j = 0; j < attributes; j++) {
                int length = reader.readInt(offset + 2);
                if ("Code".equals(reader.readUTF8(offset, chars))) {
                    sizes.put(name, reader.readInt(offset + 10));
                }
                offset += 6 + length;
            }
        }
        return sizes;
    }

    private static int skipMember(ClassReader reader, int offset) {
        int attributes = reader.readUnsignedShort(offset + 6);
        offset += 8;
        for (int j = 0; j < attributes; j++) {
            offset += 6 + reader.readInt(offset + 2);
        }
        return offset;
    }
}
