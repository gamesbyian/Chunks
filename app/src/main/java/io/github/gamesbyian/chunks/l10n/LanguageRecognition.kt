package io.github.gamesbyian.chunks.l10n

import java.text.Normalizer
import java.util.Locale

/**
 * Suggests which language a pack is written in, from its words alone and without a network. It compares each translated
 * message with everyday words for what the English message is about, so a loanword in one message proves little.
 * The answer is only ever a suggestion that a person confirms: it never accepts, refuses or activates a pack.
 */
internal object LanguageRecognition {
    /** [tag] identifies the language; [name] is its own name for itself. */
    data class Language(val tag: String, val name: String)

    sealed interface Result {
        data class Likely(val language: Language) : Result
        /** Too little text, a mixture, or languages that share these words. [candidates] are the nearest, best first. */
        data class Uncertain(val candidates: List<Language> = emptyList()) : Result
    }

    private class Concept(vararg english: String) {
        val english = Regex("\\b(?:${english.joinToString("|")})\\b", RegexOption.IGNORE_CASE)
    }

    private val concepts = listOf(Concept("files?"), Concept("folders?"), Concept("settings?"), Concept("passwords?"), Concept("search", "find"),
        Concept("deletes?", "deleted", "removes?", "removed"), Concept("cancel", "cancelled"), Concept("saves?", "saved"), Concept("speeds?"),
        Concept("errors?"), Concept("names?"), Concept("sizes?"), Concept("connections?", "connect", "connected"), Concept("downloads?", "downloading"),
        Concept("time"), Concept("language"), Concept("and"), Concept("not", "no"))

    /**
     * One language a line, one column for each concept above, alternatives with a slash. A word stands for every word that
     * starts with it; a word after = has to match whole. Marks above and below Latin letters do not count.
     */
    private const val WORDS = """
af|Afrikaans|lêer|vouer/gids|instelling|wagwoord|soek|verwyder/skrap|kanselleer|stoor/gestoor|spoed|fout|naam|grootte|verbinding/koppel|aflaai/laai af|tyd|taal|=en|=nie
ar|العربية|ملف|مجلد|إعداد|كلمة المرور/كلمة مرور|بحث|حذف/إزالة|إلغاء|حفظ|سرعة|خطأ|اسم|حجم|اتصال|تنزيل/تحميل|وقت|لغة|و|لا/لم/ليس/غير
az|Azərbaycanca|fayl|qovluq|parametr/ayar|parol/şifrə|axtar|sil|ləğv|saxla/yadda|sürət|xəta|=ad/adı|ölçü|bağlantı/qoşul|yüklə/endir|vaxt|dil|=və|deyil/=yox
bg|Български|файл|папка/папки|настройк|парола|търс|изтри/премах|отказ/отмен|запаз/запис|скорост|грешк|име|размер|връзк/свърз|изтегл/свал|време|език|=и|=не
bn|বাংলা|ফাইল|ফোল্ডার|সেটিং|পাসওয়ার্ড|অনুসন্ধান/খুঁজ|মুছ|বাতিল|সংরক্ষণ|গতি|ত্রুটি|নাম|আকার|সংযোগ|ডাউনলোড|সময়|ভাষা|এবং/ও|না/নয়
ca|Català|fitxer|carpeta/carpetes|configuració/paràmetre|contrasenya|cerca|suprimeix/elimina|cancel·la/cancella|desa/desat|velocitat|error|=nom/noms|mida|connexió/connecta|baixada/baixa/descàrreg|temps|idioma/llengua|=i|=no
cs|Čeština|soubor|složk|nastaven|heslo/hesla|hledat/hledán|smazat/odstran|zrušit/zrušen|uložit/uložen|rychlost|chyb|název/názv/jméno|velikost|připojen|stahován/stáhnout/stažen|=čas/času|jazyk|=a|=ne/není
cy|Cymraeg|ffeil|ffolder|gosodiad|cyfrinair|chwilio|dileu/tynnu|canslo|cadw|cyflymder|gwall|enw|maint|cysyllt|lawrlwytho|amser|iaith|=a/=ac|=nid/=ddim
da|Dansk|=fil/filer/filen|mappe|indstilling|adgangskode|søg|slet|annuller|gem|hastighed|fejl|navn|størrelse|forbindelse|download/hent|=tid|sprog|=og|=ikke
de|Deutsch|datei|ordner|einstellung|passwort/kennwort|suche|lösch/entfern|abbrechen/abgebrochen|speicher|geschwindigkeit|fehler|=name/namen|größe/grösse|verbindung/verbinden/verbunden|herunterlad/download|=zeit|sprache|=und|=nicht/=kein/=keine
el|Ελληνικά|αρχεί|φάκελ|ρυθμίσ|κωδικ|αναζήτ|διαγραφ/αφαίρ|ακύρωσ/άκυρο|αποθήκευ|ταχύτητ|σφάλμα|όνομα|μέγεθος|σύνδεσ|λήψ/λήψη|χρόνος/ώρα|γλώσσα|και|δεν/μη/όχι
eo|Esperanto|dosier|dosieruj/ujo|agord|pasvort|serĉ|forig/forviŝ|nulig/rezign|konserv|rapid|erar|=nomo/nomoj/nomon|grand|konekt|elŝut|temp|lingvo|=kaj|=ne
es|Español|archivo/fichero|carpeta|ajuste/configuración|contraseña|buscar/búsqueda|eliminar/borrar/eliminad|cancelar/cancelad|guardar/guardad|velocidad|error|nombre|tamaño|conexión/conectar/conectad|descarga|tiempo/hora|idioma|=y|=no
et|Eesti|fail|kaust|seade/seaded/sätted|parool/salasõna|otsi|kustuta/eemalda|tühista|salvesta|kiirus|viga|nimi|suurus|ühendu|allalaadi/laadi alla|=aeg|keel|=ja|=ei
eu|Euskara|fitxategi|karpeta|ezarpen|pasahitz|bilatu/bilaketa|ezabatu/kendu|utzi/ezeztatu|gorde|abiadura|errore|izen|tamaina|konexio|deskarga/jaitsi|denbora|hizkuntza|=eta|=ez
fa|فارسی|پرونده/فایل|پوشه|تنظیمات|گذرواژه/رمز عبور|جستجو|حذف|لغو|ذخیره|سرعت|خطا|نام|اندازه/حجم|اتصال|بارگیری/دانلود|زمان|زبان|و|نیست/نشد
fi|Suomi|tiedosto|kansio|asetuks/asetus|salasana|etsi/haku/hae|poista|peruuta/peruut|tallenn|nopeus|virhe|=nimi/nimen|koko|yhtey/yhdist|lataa/lataus/lataa|=aika|kieli|=ja|=ei
fil|Filipino|=file|=folder|setting|password|maghanap/hanapin|tanggalin/burahin|kanselahin|i-save/na-save|bilis|error|pangalan|laki|koneksyon/kumonekta|i-download/pag-download|oras|wika|=at|=hindi
fr|Français|fichier|dossier|paramètre/réglage|mot de passe|recherch|supprim/retirer|annul|enregistr|vitesse|erreur|=nom/noms|taille|connexion/connect|téléchargement/télécharg|temps/heure|langue|=et|=pas/=non
ga|Gaeilge|comhad|fillteán|socruithe/socrú|pasfhocal|cuardach/cuardaigh|scrios/bain|cealaigh|sábháil|luas|earráid|ainm|méid|ceangal|íoslódáil|=am|teanga|=agus|=ní/=níl
gl|Galego|ficheiro/arquivo|cartafol|configuración/axuste|contrasinal|buscar/busca|eliminar/borrar|cancelar|gardar/gardad|velocidade|erro|=nome/nomes|tamaño|conexión|descarga|tempo/hora|lingua/idioma|=e|=non
he|עברית|קובץ/קבצים/הקובץ/הקבצים|תיקי|הגדרות|סיסמ|חיפוש/חפש|מחק/הסר/מחיק|ביטול/בטל|שמור/שמיר|מהירות|שגיא|שם|גודל|חיבור|הורד|זמן|שפה|ו|לא/אין
hi|हिन्दी|फ़ाइल/फाइल|फ़ोल्डर/फोल्डर|सेटिंग|पासवर्ड|खोज|हटा|रद्द|सहेज|गति|त्रुटि|नाम|आकार|कनेक्शन|डाउनलोड|समय|भाषा|और|नहीं
hr|Hrvatski|datotek|=mapa/mape/mapu|postavk|lozink|traži/pretraž|izbriš/ukloni|odustani/otkaži|spremi/spremlj|brzin|grešk/pogrešk|naziv/=ime|veličin|veza/povezi|preuzim|vrijeme|jezik|=i|=ne/nije
hu|Magyar|fájl|mappa|beállítás|jelszó|keresés/keres|törlés/töröl/eltávolít|mégse/megszakít|mentés/ment|sebesség|hiba|=név/neve|méret|kapcsolat|letölt|=idő|nyelv|=és|=nem/=nincs
hy|Հայերեն|ֆայլ|պանակ|կարգավորում|գաղտնաբառ|որոն|ջնջել/հեռացնել|չեղարկել|պահել/պահպան|արագություն|սխալ|անուն|չափ|կապ|ներբեռն|ժամանակ|լեզու|և|չի/ոչ
id|Bahasa Indonesia|berkas/=file|=folder|pengaturan/setelan|kata sandi/sandi|cari/pencarian|hapus|batal|simpan|kecepatan|kesalahan/galat|=nama|ukuran|koneksi/sambungan|unduh|waktu|bahasa|=dan|=tidak
is|Íslenska|skrá|mappa/möppu|stilling|lykilorð/aðgangsorð|leita|eyða/fjarlægja|hætta við|vista|hraði|villa|nafn|stærð|tenging|niðurhal/sækja|tími|tungumál|=og|=ekki
it|Italiano|=file|cartella/cartelle|impostazion|password|cerca/ricerca|elimina/rimuovi/rimoss|annulla|salva|velocità|errore|=nome/nomi|dimension|connession/connett|scarica/scaricamento/download|tempo|lingua|=e|=non
ja|日本語|ファイル|フォルダ|設定|パスワード|検索|削除|キャンセル|保存|速度|エラー|名前|サイズ|接続|ダウンロード|時間/時刻|言語|と/および|ない/ません
ka|ქართული|ფაილ|საქაღალდე|პარამეტრ|პაროლ|ძებნა/ძიება|წაშლა/წაშალ|გაუქმება|შენახვა|სიჩქარე|შეცდომა|სახელ|ზომა|კავშირ|ჩამოტვირთვ|დრო|ენა|და|არ
kk|Қазақша|файл|қалта|параметр/баптау|құпиясөз/құпия сөз|іздеу|жою/өшіру|болдырмау|сақтау|жылдамдық|қате|атау|өлшем|қосылым/байланыс|жүктеп алу/жүктеу|уақыт|тіл|және|емес/жоқ
ko|한국어|파일|폴더|설정|비밀번호/암호|검색|삭제/제거|취소|저장|속도|오류|이름|크기|연결|다운로드|시간|언어|및|않/없
lt|Lietuvių|failas/failai/failo/failą|aplank|nustatym|slaptažod|ieškoti/paieška|ištrinti/pašalinti|atšaukti|įrašyti/išsaugoti|greitis|klaida|pavadinim/vardas|dydis|ryšys/prisijung|atsisiunt/atsisiųsti|laikas|kalba|=ir|=ne/nėra
lv|Latviešu|=fails/faila/failu/faili|mape|iestatījum|parole|meklēt|dzēst/noņemt|atcelt|saglabāt|ātrum|kļūda|nosaukum|izmērs|savienojum|lejupielād|laiks|valoda|=un|=nav/=ne
ms|Bahasa Melayu|=fail|=folder|tetapan|kata laluan|cari/carian|padam/buang|batal|simpan|kelajuan|ralat|=nama|saiz|sambungan|muat turun|masa|bahasa|=dan|=tidak
nb|Norsk bokmål|=fil/filer/filen|mappe|innstilling|passord|søk|slett/fjern|avbryt|lagre|hastighet|feil|navn|størrelse|tilkobling/forbindelse|nedlast/last ned|=tid|språk|=og|=ikke
nl|Nederlands|bestand|map/mappen|instelling|wachtwoord|zoek|verwijder|annuleren/annuleer|opslaan/opgeslagen/bewaar|snelheid|fout|naam|grootte|verbinding|download|tijd|taal|=en|=niet/=geen
pl|Polski|plik|folder/katalog|ustawie|hasło/hasła|szukaj/wyszukaj|usuń/usuwan|anuluj|zapisz/zapisan|prędkość/szybkość|błąd/błęd|nazw|rozmiar|połączeni|pobieran/pobierz|czas|język|=i|=nie
pt|Português|arquivo/ficheiro|pasta|configuraç/definiç|senha/palavra-passe|pesquisar/procurar/buscar|excluir/eliminar/apagar/remover|cancelar|salvar/guardar/salvo|velocidade|erro|=nome/nomes|tamanho|conexão/ligação/conectar|baixar/transferência/transferir/download|tempo/hora|idioma|=e|=não
ro|Română|fișier|dosar/folder|setări|parol|căutare/caută|șterge/elimin|anuleaz|salveaz/salvat|viteză|eroare|=nume/numele|dimensiune/mărime|conexiune/conect|descărc|=timp/timpul|limb|=și|=nu
ru|Русский|файл|папк|настройк/параметр|парол|поиск/найти|удал|отмен|сохран|скорост|ошибк|имя/название|размер|соединени/подключ|загруз/скач|время|язык|=и|=не/=нет
sk|Slovenčina|súbor|priečin|nastaven|heslo/hesla|hľadať/hľadan|odstrániť/zmazať/vymazať|zrušiť/zrušen|uložiť/uložen|rýchlosť|chyb|názov/názv/meno|veľkosť|pripojen|sťahovan/stiahnu|=čas/času|jazyk|=a|=nie
sl|Slovenščina|datotek|=mapa/mape/mapo|nastavit|geslo|iskanje/išči|izbriši/odstrani|prekliči|shrani|hitrost|napak|=ime/imena|velikost|povezav|prenos/prenesi|čas|jezik|=in|=ne/ni
sq|Shqip|skedar/kartel|dosje|rregullim/cilësim/parametr|fjalëkalim|kërko|fshi/hiq|anulo|ruaj|shpejtësi|gabim|emër/emri|madhësi|lidhj|shkarko|kohë/koha|gjuh|=dhe|=nuk/=jo
sr|Српски|датотек/фајл/datotek/fajl|фасцикл/фолдер/fascikl/folder|подешавањ/podešavanj|лозинк/lozink|претраж/тражи/pretraž/traži|избриш/уклони/obriš/izbriš/ukloni|откажи/otkaži|сачувај/sačuvaj|брзин/brzin|грешк/grešk|назив/=име/naziv/=ime|величин/veličin|вез/повез/veza/povez|преузим/preuzim|време/vreme|језик/jezik|=и/=i|=не/није/=ne/nije
sv|Svenska|=fil/filer/filen|mapp|inställning|lösenord|sök|ta bort/radera|avbryt|spara|hastighet|=fel/felet|namn|storlek|anslut|nedladd/hämta/ladda ner|=tid|språk|=och|=inte/=ej
sw|Kiswahili|faili|folda|mipangilio|nenosiri|tafuta|futa/ondoa|ghairi|hifadhi|kasi|hitilafu/kosa|=jina|ukubwa|muunganisho/unganisha|pakua/upakuaji|muda/wakati|lugha|=na|=si/=hakuna
ta|தமிழ்|கோப்பு|கோப்புறை|அமைப்பு|கடவுச்சொல்|தேடு/தேடல்|நீக்கு|ரத்து|சேமி|வேகம்|பிழை|பெயர்|அளவு|இணைப்பு|பதிவிறக்க|நேரம்|மொழி|மற்றும்|இல்லை
te|తెలుగు|ఫైల్|ఫోల్డర్|సెట్టింగ్|పాస్‌వర్డ్/పాస్వర్డ్|వెతుకు/శోధన|తొలగించు|రద్దు|సేవ్|వేగం|లోపం|పేరు|పరిమాణం|కనెక్షన్|డౌన్‌లోడ్/డౌన్లోడ్|సమయం|భాష|మరియు|లేదు/కాదు
th|ไทย|ไฟล์|โฟลเดอร์|การตั้งค่า|รหัสผ่าน|ค้นหา|ลบ|ยกเลิก|บันทึก|ความเร็ว|ข้อผิดพลาด|ชื่อ|ขนาด|เชื่อมต่อ|ดาวน์โหลด|เวลา|ภาษา|และ|ไม่
tr|Türkçe|dosya|klasör|ayar|parola/şifre|=ara/arama/bul|=sil/silin/kaldır|iptal|kaydet/kayded|=hız/hızı|=hata/hatası|=ad/=adı/=isim|boyut|bağlantı/bağlan|indir|zaman/=süre|=dil/dili|=ve|değil/=yok
uk|Українська|файл|папк/тек|налаштуван/параметр|парол|пошук/шукати|видал|скасув|зберег/збереж|швидк|помилк|=ім'я/=імʼя/назв|розмір|з'єднан/зʼєднан/підключ|завантаж|=час/часу|мов|=і/=та/=й|=не/немає
ur|اردو|فائل|فولڈر|ترتیبات|پاس ورڈ|تلاش|حذف|منسوخ|محفوظ|رفتار|خرابی|نام|سائز|کنکشن|ڈاؤن لوڈ|وقت|زبان|اور|نہیں
uz|Oʻzbekcha|fayl|jild/papka|sozlama|parol|qidir|oʻchir/o'chir|bekor|saqla|tezlik|xato|=nomi/=nom|hajmi/oʻlcham|ulan|yuklab ol/yuklab|vaqt|=til/tili|=va|emas/yoʻq/yo'q
vi|Tiếng Việt|tệp/tập tin|thư mục|cài đặt|mật khẩu|tìm|xóa/xoá|hủy/huỷ|=lưu|tốc độ|lỗi|=tên|kích thước|kết nối|tải xuống/tải về|thời gian|ngôn ngữ|=và|=không
zh-Hans|简体中文|文件|文件夹|设置|密码|搜索/查找|删除/移除|取消|保存|速度|错误|名称|大小|连接|下载|时间|语言|和|不/未/没有
zh-Hant|繁體中文|檔案|資料夾|設定|密碼|搜尋|刪除/移除|取消|儲存|速度|錯誤|名稱|大小|連線/連接|下載|時間|語言|和/與|不/未/沒有
"""

    private class Term(word: String) {
        val whole = word.startsWith('=')
        val text = plain(word.removePrefix("="))
        /** Scripts that do not put spaces between words, or join short words to the next, match anywhere. */
        val anywhere = text.any { it.code >= 0x0590 && Character.UnicodeScript.of(it.code).let { s -> s != Character.UnicodeScript.LATIN && s != Character.UnicodeScript.CYRILLIC } }
        fun within(message: String): Boolean {
            if (anywhere && text.length > 1) return text in message
            var at = message.indexOf(text)
            while (at >= 0) {
                val starts = at == 0 || !message[at - 1].isLetterOrDigit()
                val end = at + text.length
                if (starts && (!whole && text.length > 1 && !anywhere || end == message.length || !message[end].isLetterOrDigit() || anywhere)) return true
                at = message.indexOf(text, at + 1)
            }
            return false
        }
    }
    private class Vocabulary(val language: Language, val terms: List<List<Term>>)

    private val vocabularies: List<Vocabulary> by lazy {
        WORDS.trim().lines().map { line ->
            val cells = line.split('|')
            check(cells.size == concepts.size + 2) { "${cells[0]} has ${cells.size - 2} words" }
            Vocabulary(Language(cells[0], cells[1]), cells.drop(2).map { cell -> cell.split('/').map(::Term) })
        }
    }

    val languages: List<Language> by lazy {
        (vocabularies.map { it.language } + KLINGON + PIG_LATIN).sortedBy { it.name.lowercase(Locale.ROOT) }
    }
    val KLINGON = Language("tlh", "tlhIngan Hol")
    val PIG_LATIN = Language("en-x-piglatin", "Igpay Atinlay")

    /** [messages] are the validated translations by id. Claims in the file, English fallback and parameter names play no part. */
    fun identify(messages: Map<String, String>, catalog: LanguageCatalog): Result {
        val pairs = messages.entries.sortedBy { it.key }.mapNotNull { (id, text) ->
            catalog.entries[id]?.let { it.english.replace(PARAMETER, " ") to text.replace(PARAMETER, " ") }
        }.filter { (english, text) -> text.any(Char::isLetter) && !text.trim().equals(english.trim(), true) }.take(MAX_MESSAGES)
        if (pigLatin(pairs)) return Result.Likely(PIG_LATIN)
        if (klingon(pairs)) return Result.Likely(KLINGON)

        val evidence = concepts.map { concept ->
            pairs.asSequence().filter { concept.english.containsMatchIn(it.first) }.take(MAX_EXAMPLES).map { plain(it.second) }.toList()
        }
        val available = evidence.count { it.isNotEmpty() }
        val found = vocabularies.map { language -> evidence.mapIndexed { i, texts ->
            if (texts.isEmpty()) null else language.terms[i].filter { term -> texts.count(term::within) * 4 >= texts.size }
                .takeIf { it.isNotEmpty() && texts.count { text -> it.any { term -> term.within(text) } } * 3 >= texts.size }
        } }
        // A word that many languages share says little about any one of them.
        val shared = concepts.indices.map { i -> found.count { it[i] != null } }
        val scores = vocabularies.mapIndexed { at, language ->
            val hits = found[at].count { it != null }
            Triple(language.language, hits, found[at].withIndex().sumOf { (i, terms) -> if (terms == null) 0.0 else 1.0 / shared[i] })
        }.filter { it.second > 0 }.sortedWith(compareByDescending<Triple<Language, Int, Double>> { it.third }.thenBy { it.first.tag })
        val best = scores.firstOrNull() ?: return Result.Uncertain()
        val next = scores.getOrNull(1)
        val clear = best.second >= MIN_CONCEPTS && best.second * 2 >= available && best.third >= MIN_SCORE &&
            (next == null || best.third >= next.third * MARGIN && best.second > next.second)
        return if (clear) Result.Likely(best.first)
            else Result.Uncertain(scores.filter { it.second >= 2 && it.third * 2 >= best.third }.take(4).map { it.first })
    }

    private fun words(text: String) = WORD.findAll(text).map { it.value }

    /** Every word is an English word of the same message with its opening consonants moved to the end, or a vowel ending added. */
    private fun pigLatin(pairs: List<Pair<String, String>>): Boolean {
        var formed = 0; var total = 0; val different = HashSet<String>()
        for ((english, text) in pairs) {
            val source = words(english).map { it.lowercase(Locale.ROOT).replace(Regex("['’-]"), "") }.filter { it.length > 1 || it == "a" || it == "i" }.toSet()
            val expected = source.flatMapTo(HashSet(), ::pigForms)
            for (word in words(text)) {
                val plain = word.lowercase(Locale.ROOT).replace(Regex("['’-]"), "")
                if (plain in source || plain.length < 2) continue
                total++
                if (plain in expected) { formed++; different += plain }
            }
        }
        return different.size >= 8 && formed * 10 >= total * 7
    }

    internal fun pigForms(word: String): List<String> {
        val start = word.indices.firstOrNull { i -> word[i] in "aeiou" && !(word[i] == 'u' && i > 0 && word[i - 1] == 'q') || word[i] == 'y' && i > 0 } ?: 0
        return if (start == 0) listOf("way", "yay", "ay", "hay", "nay").map { word + it }
            else listOf(word.substring(start) + word.substring(0, start) + "ay", word.substring(1) + word[0] + "ay")
    }

    /** Capital letters inside words, and glottal stops, in syllables that only this spelling allows; then its own words. */
    private fun klingon(pairs: List<Pair<String, String>>): Boolean {
        val all = pairs.flatMap { (_, text) -> words(text).toList() }.filter { it.length > 1 }
        val spelled = all.filter { KLINGON_WORD.matches(it) }
        val marked = spelled.filter { word -> word.drop(1).any(Char::isUpperCase) || '\'' in word || '’' in word }.toSet()
        val known = spelled.mapTo(HashSet()) { it.replace('’', '\'') }.count { word -> KLINGON_WORDS.any { word == it || it.length > 2 && it in word } }
        return marked.size >= 5 && known >= 4 && spelled.size * 10 >= all.size * 6
    }

    /** Lower case without marks on Latin letters, for comparison only. The pack's own text is never changed. */
    internal fun plain(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        val out = StringBuilder(decomposed.length)
        for (c in decomposed) if (c !in '\u0300'..'\u036F') out.append(when (c) { 'ł' -> 'l'; 'ø' -> 'o'; 'đ' -> 'd'; 'ı' -> 'i'; '’', 'ʼ', 'ʻ' -> '\''; else -> c })
        // Esperanto without its own letters writes cx, gx, hx, jx, sx and ux.
        return X_SYSTEM.replace(Normalizer.normalize(out, Normalizer.Form.NFC), "$1")
    }

    private val PARAMETER = Regex("\\{[A-Za-z0-9]+(?:, *(?:plural|select),)?|[{}#]|\\b(?:one|two|few|many|zero|other|yes) *(?=\\{)")
    private val WORD = Regex("[\\p{L}\\p{M}]+(?:['’-][\\p{L}\\p{M}]+)*['’]?|['’][\\p{L}]+['’]?")
    private val X_SYSTEM = Regex("([cghjsu])x")
    private val KLINGON_WORD = Regex("(?:(?:tlh|ch|gh|ng|[bDHjlmnpqQrStvwy'’])[aeIou](?:rgh|[yw]['’]|tlh|ch|gh|ng(?![aeIou])|[bDHjlmnpqQrStvwy'’])?)+")
    private val KLINGON_WORDS = setOf("teywI'", "pong", "nej", "qIl", "pol", "Qaw'", "teq", "Do", "Qagh", "poH", "Hol", "'ej", "pagh", "Hoch",
        "'oH", "tagh", "mev", "jan", "De'", "ngeH", "lo'", "So'", "'ang", "rar", "ghItlh", "pegh", "mu'", "DuH", "wIv", "choH", "DoS", "tlhap",
        "rIn", "yInej", "be'", "tu'lu'", "Hap", "Hev", "ghom", "chu'", "tIn", "patlh", "vI'")
    private const val MAX_MESSAGES = 4_000
    private const val MAX_EXAMPLES = 60
    private const val MIN_CONCEPTS = 4
    private const val MIN_SCORE = 1.6
    private const val MARGIN = 1.4
}
