import com.atilika.kuromoji.dict.TokenInfoDictionary;
import com.atilika.kuromoji.util.SimpleResourceResolver;
import java.io.DataInputStream;

/** Build-time export of the pinned UniDic Kana Accent 2.1.2 data, not an Android dependency. */
public final class UniDicExport {
    public static void main(String[] args) throws Exception {
        Class<?> owner = Class.forName("com.atilika.kuromoji.unidic.kanaaccent.Tokenizer");
        SimpleResourceResolver resolver = new SimpleResourceResolver(owner);
        int count;
        try (DataInputStream in = new DataInputStream(resolver.resolve("tokenInfoDictionary.bin"))) {
            int bytes = in.readInt();
            in.readInt(); // Buffer size metadata in Kuromoji 0.9.0.
            count = in.readInt();
            int tokenFields = in.readInt(), posFields = in.readInt(), features = in.readInt();
            if (tokenFields != 3 || posFields != 6 || features != 20 || bytes != 20 + count * 92) {
                throw new IllegalStateException("Unexpected pinned dictionary format");
            }
        }
        TokenInfoDictionary dictionary = TokenInfoDictionary.newInstance(resolver);
        for (int id = 0; id < count; id++) {
            String[] f = dictionary.getAllFeaturesArray(id);
            if (f.length != 26) throw new IllegalStateException("Unexpected UniDic field count");
            // Exact written/inflected form, pronunciation, accent, POS and conjugation.
            System.out.println(String.join("\t", f[8], f[9], f[17], f[23], f[0], f[1], f[5]));
        }
        System.err.println("exported_entries=" + count);
    }
}
