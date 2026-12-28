package lightcone.plugin;

/**
 * 外掛無限呼叫自己時，堆疊會在任何一步用完。正好停在記帳做到一半的地方，鎖就不會放開，或少結束一層呼叫，之後整台伺服器都會
 * 停住。所以動到這些狀態之前先確認剩下的空間夠做完，不夠就在什麼都還沒改的時候丟出 {@link StackOverflowError}。
 *
 * <p>JVM 在進入方法時檢查堆疊，檢查的範圍包含這個方法自己的框架。這裡往下呼叫幾次框架很大的方法。
 */
final class StackRoom {

    /** 每一層約 600 位元組，合計 9 KB 以上；直譯執行時約兩倍。 */
    static final int LEVELS = 16;
    /**
     * 一個框架抵幾層。框架越大，往下的次數越少：處理器只記得最近三十幾次呼叫要回到哪裡，再多就每次都要重新猜，要花的時間多好幾倍。
     */
    private static final int LEVELS_PER_FRAME = 4;
    /** 每幾次才真的讀 {@link #WORDS}，每條執行緒的第一次就讀。從來沒有走過的路，編譯時會整段拿掉，框架也就不會變大。 */
    private static final int READ_EVERY = 16;
    /** 內容永遠是 0。 */
    private static final long[] WORDS = new long[300];

    private StackRoom() {}

    /** 給不常經過的地方使用。 */
    static void ensure() {
        ensure(1);
    }

    /**
     * @param turn 同一條執行緒每次都要加一的數字，從 1 開始
     * @throws StackOverflowError 剩下的空間不夠
     */
    static void ensure(final int turn) {
        ensure(LEVELS, turn);
    }

    /** 外層已經確認過、裡面又會再確認一次時，外層要多要一些，裡面才不會在改到一半時不夠。 */
    static void ensure(final int levels, final int turn) {
        if (dig((levels + LEVELS_PER_FRAME - 1) / LEVELS_PER_FRAME, WORDS, reads(turn)) != 0L) {
            throw new AssertionError(); // 要用到結果，呼叫才不會被編譯器拿掉
        }
    }

    /** 這一次要不要真的讀。數字加到溢位變成負數之後也要照樣輪到。 */
    static boolean reads(final int turn) {
        return (turn & (READ_EVERY - 1)) == 1;
    }

    /** 和 {@link #ensure(int, int)} 相同，不夠時回傳 {@code false}。 */
    static boolean has(final int levels, final int turn) {
        try {
            ensure(levels, turn);
            return true;
        } catch (final StackOverflowError full) {
            return false;
        }
    }

    /** 讀出來的 300 個值在往下呼叫的期間都還要用，只能放在框架裡。 */
    private static long dig(final int frames, final long[] words, final boolean read) {
        if (!read) {
            return frames == 0 ? 0L : dig(frames - 1, words, false);
        }
        final long a0 = words[0], a1 = words[1], a2 = words[2], a3 = words[3], a4 = words[4], a5 = words[5], a6 = words[6], a7 = words[7], a8 = words[8], a9 = words[9];
        final long a10 = words[10], a11 = words[11], a12 = words[12], a13 = words[13], a14 = words[14], a15 = words[15], a16 = words[16], a17 = words[17], a18 = words[18], a19 = words[19];
        final long a20 = words[20], a21 = words[21], a22 = words[22], a23 = words[23], a24 = words[24], a25 = words[25], a26 = words[26], a27 = words[27], a28 = words[28], a29 = words[29];
        final long a30 = words[30], a31 = words[31], a32 = words[32], a33 = words[33], a34 = words[34], a35 = words[35], a36 = words[36], a37 = words[37], a38 = words[38], a39 = words[39];
        final long a40 = words[40], a41 = words[41], a42 = words[42], a43 = words[43], a44 = words[44], a45 = words[45], a46 = words[46], a47 = words[47], a48 = words[48], a49 = words[49];
        final long a50 = words[50], a51 = words[51], a52 = words[52], a53 = words[53], a54 = words[54], a55 = words[55], a56 = words[56], a57 = words[57], a58 = words[58], a59 = words[59];
        final long a60 = words[60], a61 = words[61], a62 = words[62], a63 = words[63], a64 = words[64], a65 = words[65], a66 = words[66], a67 = words[67], a68 = words[68], a69 = words[69];
        final long a70 = words[70], a71 = words[71], a72 = words[72], a73 = words[73], a74 = words[74], a75 = words[75], a76 = words[76], a77 = words[77], a78 = words[78], a79 = words[79];
        final long a80 = words[80], a81 = words[81], a82 = words[82], a83 = words[83], a84 = words[84], a85 = words[85], a86 = words[86], a87 = words[87], a88 = words[88], a89 = words[89];
        final long a90 = words[90], a91 = words[91], a92 = words[92], a93 = words[93], a94 = words[94], a95 = words[95], a96 = words[96], a97 = words[97], a98 = words[98], a99 = words[99];
        final long a100 = words[100], a101 = words[101], a102 = words[102], a103 = words[103], a104 = words[104], a105 = words[105], a106 = words[106], a107 = words[107], a108 = words[108], a109 = words[109];
        final long a110 = words[110], a111 = words[111], a112 = words[112], a113 = words[113], a114 = words[114], a115 = words[115], a116 = words[116], a117 = words[117], a118 = words[118], a119 = words[119];
        final long a120 = words[120], a121 = words[121], a122 = words[122], a123 = words[123], a124 = words[124], a125 = words[125], a126 = words[126], a127 = words[127], a128 = words[128], a129 = words[129];
        final long a130 = words[130], a131 = words[131], a132 = words[132], a133 = words[133], a134 = words[134], a135 = words[135], a136 = words[136], a137 = words[137], a138 = words[138], a139 = words[139];
        final long a140 = words[140], a141 = words[141], a142 = words[142], a143 = words[143], a144 = words[144], a145 = words[145], a146 = words[146], a147 = words[147], a148 = words[148], a149 = words[149];
        final long a150 = words[150], a151 = words[151], a152 = words[152], a153 = words[153], a154 = words[154], a155 = words[155], a156 = words[156], a157 = words[157], a158 = words[158], a159 = words[159];
        final long a160 = words[160], a161 = words[161], a162 = words[162], a163 = words[163], a164 = words[164], a165 = words[165], a166 = words[166], a167 = words[167], a168 = words[168], a169 = words[169];
        final long a170 = words[170], a171 = words[171], a172 = words[172], a173 = words[173], a174 = words[174], a175 = words[175], a176 = words[176], a177 = words[177], a178 = words[178], a179 = words[179];
        final long a180 = words[180], a181 = words[181], a182 = words[182], a183 = words[183], a184 = words[184], a185 = words[185], a186 = words[186], a187 = words[187], a188 = words[188], a189 = words[189];
        final long a190 = words[190], a191 = words[191], a192 = words[192], a193 = words[193], a194 = words[194], a195 = words[195], a196 = words[196], a197 = words[197], a198 = words[198], a199 = words[199];
        final long a200 = words[200], a201 = words[201], a202 = words[202], a203 = words[203], a204 = words[204], a205 = words[205], a206 = words[206], a207 = words[207], a208 = words[208], a209 = words[209];
        final long a210 = words[210], a211 = words[211], a212 = words[212], a213 = words[213], a214 = words[214], a215 = words[215], a216 = words[216], a217 = words[217], a218 = words[218], a219 = words[219];
        final long a220 = words[220], a221 = words[221], a222 = words[222], a223 = words[223], a224 = words[224], a225 = words[225], a226 = words[226], a227 = words[227], a228 = words[228], a229 = words[229];
        final long a230 = words[230], a231 = words[231], a232 = words[232], a233 = words[233], a234 = words[234], a235 = words[235], a236 = words[236], a237 = words[237], a238 = words[238], a239 = words[239];
        final long a240 = words[240], a241 = words[241], a242 = words[242], a243 = words[243], a244 = words[244], a245 = words[245], a246 = words[246], a247 = words[247], a248 = words[248], a249 = words[249];
        final long a250 = words[250], a251 = words[251], a252 = words[252], a253 = words[253], a254 = words[254], a255 = words[255], a256 = words[256], a257 = words[257], a258 = words[258], a259 = words[259];
        final long a260 = words[260], a261 = words[261], a262 = words[262], a263 = words[263], a264 = words[264], a265 = words[265], a266 = words[266], a267 = words[267], a268 = words[268], a269 = words[269];
        final long a270 = words[270], a271 = words[271], a272 = words[272], a273 = words[273], a274 = words[274], a275 = words[275], a276 = words[276], a277 = words[277], a278 = words[278], a279 = words[279];
        final long a280 = words[280], a281 = words[281], a282 = words[282], a283 = words[283], a284 = words[284], a285 = words[285], a286 = words[286], a287 = words[287], a288 = words[288], a289 = words[289];
        final long a290 = words[290], a291 = words[291], a292 = words[292], a293 = words[293], a294 = words[294], a295 = words[295], a296 = words[296], a297 = words[297], a298 = words[298], a299 = words[299];
        final long rest = frames == 0 ? 0L : dig(frames - 1, words, false);
        return rest | a0 | a1 | a2 | a3 | a4 | a5 | a6 | a7 | a8 | a9 | a10 | a11 | a12 | a13 | a14 | a15 | a16 | a17 | a18 | a19
            | a20 | a21 | a22 | a23 | a24 | a25 | a26 | a27 | a28 | a29 | a30 | a31 | a32 | a33 | a34 | a35 | a36 | a37 | a38 | a39
            | a40 | a41 | a42 | a43 | a44 | a45 | a46 | a47 | a48 | a49 | a50 | a51 | a52 | a53 | a54 | a55 | a56 | a57 | a58 | a59
            | a60 | a61 | a62 | a63 | a64 | a65 | a66 | a67 | a68 | a69 | a70 | a71 | a72 | a73 | a74 | a75 | a76 | a77 | a78 | a79
            | a80 | a81 | a82 | a83 | a84 | a85 | a86 | a87 | a88 | a89 | a90 | a91 | a92 | a93 | a94 | a95 | a96 | a97 | a98 | a99
            | a100 | a101 | a102 | a103 | a104 | a105 | a106 | a107 | a108 | a109 | a110 | a111 | a112 | a113 | a114 | a115 | a116 | a117 | a118 | a119
            | a120 | a121 | a122 | a123 | a124 | a125 | a126 | a127 | a128 | a129 | a130 | a131 | a132 | a133 | a134 | a135 | a136 | a137 | a138 | a139
            | a140 | a141 | a142 | a143 | a144 | a145 | a146 | a147 | a148 | a149 | a150 | a151 | a152 | a153 | a154 | a155 | a156 | a157 | a158 | a159
            | a160 | a161 | a162 | a163 | a164 | a165 | a166 | a167 | a168 | a169 | a170 | a171 | a172 | a173 | a174 | a175 | a176 | a177 | a178 | a179
            | a180 | a181 | a182 | a183 | a184 | a185 | a186 | a187 | a188 | a189 | a190 | a191 | a192 | a193 | a194 | a195 | a196 | a197 | a198 | a199
            | a200 | a201 | a202 | a203 | a204 | a205 | a206 | a207 | a208 | a209 | a210 | a211 | a212 | a213 | a214 | a215 | a216 | a217 | a218 | a219
            | a220 | a221 | a222 | a223 | a224 | a225 | a226 | a227 | a228 | a229 | a230 | a231 | a232 | a233 | a234 | a235 | a236 | a237 | a238 | a239
            | a240 | a241 | a242 | a243 | a244 | a245 | a246 | a247 | a248 | a249 | a250 | a251 | a252 | a253 | a254 | a255 | a256 | a257 | a258 | a259
            | a260 | a261 | a262 | a263 | a264 | a265 | a266 | a267 | a268 | a269 | a270 | a271 | a272 | a273 | a274 | a275 | a276 | a277 | a278 | a279
            | a280 | a281 | a282 | a283 | a284 | a285 | a286 | a287 | a288 | a289 | a290 | a291 | a292 | a293 | a294 | a295 | a296 | a297 | a298 | a299;
    }
}
