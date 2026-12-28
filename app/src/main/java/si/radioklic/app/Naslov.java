package si.radioklic.app;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Branje naslova skladbe iz toka in iskanje besed za govor. */
final class Naslov {
    private static final Pattern P = Pattern.compile("StreamTitle='(.*?)';", Pattern.DOTALL);

    private Naslov() { }

    /** Vrne naslov ali null, če ga v podatkih ni. Slovenske postaje pošiljajo UTF-8 ali windows-1250. */
    static String preberi(byte[] b) {
        if (b == null) return null;
        String s;
        try { s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString(); }
        catch (CharacterCodingException e) { s = new String(b, Charset.forName("windows-1250")); }
        Matcher m = P.matcher(s);
        return m.find() ? m.group(1).trim() : null;
    }

    /** besede: ločene s podpičjem; velike/male črke in strešice niso pomembne. */
    static boolean vsebuje(String naslov, String besede) {
        String t = poenostavi(naslov);
        for (String k : besede.split(";")) {
            k = poenostavi(k).trim();
            if (!k.isEmpty() && t.contains(k)) return true;
        }
        return false;
    }

    private static String poenostavi(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }
}
