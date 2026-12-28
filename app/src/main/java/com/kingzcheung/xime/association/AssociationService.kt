package com.kingzcheung.xime.association

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object AssociationService {
    /** 补全按前一个词重排时，先按词频取多少个来排（Brown 语料：20 个 70.8%、30 个 71.2%、50 个 71.7%，每键 4–10 µs）。 */
    private const val CONTEXT_POOL = 30
    /** 英文直接输入学到的词存在哪一份（[DirectWordLearning]）。 */
    internal const val ENGLISH_LEARNING = "en"
    private const val TAG = "AssociationService"
    private const val CONTRACTIONS_FILE = "english_contractions.txt"
    private const val ENGLISH_LETTERS = "abcdefghijklmnopqrstuvwxyz"
    
    @Volatile private var trieEngine: TrieAssociationEngine? = null
    /** 英文补全用的缩写表（im → I'm）；读不到就不给缩写，补全照常。 */
    @Volatile private var contractions: com.kingzcheung.xime.glide.EnglishContractions? = null
    @Volatile private var isInitialized = false
    private val initializationMutex = Mutex()
    
    suspend fun initialize(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (isInitialized) {
            return@withContext true
        }
        
        initializationMutex.withLock {
            if (isInitialized) return@withLock true

            try {
                val engine = TrieAssociationEngine.getInstance()
                val trieInit = engine.initialize(context)
                if (trieInit) trieEngine = engine
                if (trieInit) contractions = runCatching {
                    context.assets.open(CONTRACTIONS_FILE).bufferedReader()
                        .useLines { com.kingzcheung.xime.glide.EnglishContractions(it.toList().asSequence()) }
                }.getOrNull()
                isInitialized = trieInit
                Log.i(TAG, "Association service initialized: trie=$trieInit")
                trieInit
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize association service", e)
                false
            }
        }
    }
    
    suspend fun getAssociations(
        context: Context,
        inputText: String,
        isAsciiMode: Boolean,
        topK: Int = 5
    ): List<String> = withContext(Dispatchers.Default) {
        if (inputText.isEmpty()) {
            return@withContext emptyList()
        }
        
        try {
            if (isAsciiMode) {
                getEnglishAssociations(context, inputText, topK)
            } else {
                getChineseAssociations(context, inputText, topK).map { it.text }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get associations", e)
            emptyList()
        }
    }
    
    /**
     * 英文单词方案（Rime cyime_english，字母先进组字区）用：打的字母不是词时的改正词，和直接上屏英文同一段纠错
     * （[TypoCorrection]：这块键盘的实测键距 + 前一个词 + 拆连写词）。不是词、没开「拼错时给正确的词」、词表没读好时为空。
     * [previousWord] 只在有前后词表时才读。
     */
    internal suspend fun englishWordFixes(
        context: Context,
        typed: String,
        limit: Int,
        previousWord: suspend () -> String?,
    ): List<String> {
        if (!typoCorrectionOn(context) || typed.length !in TypoCorrection.MIN_LENGTH..24 ||
            !typed.all { it in 'a'..'z' || it in 'A'..'Z' }) return emptyList()
        if (!initialize(context)) return emptyList()
        val engine = trieEngine ?: return emptyList()
        val lower = typed.lowercase()
        if (engine.rankOf(lower) != null) return emptyList()
        val lm = englishContext(context)
        val previous = if (lm == null) null else try { previousWord() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) { null }
        return TypoCorrection.scored(lower, ENGLISH_LETTERS, limit = limit, previous = previous, context = lm,
            splits = true, keys = keyDistance(), rank = engine::rankOf).map { WordLexicon.cased(it.first, typed) }
    }

    /**
     * 英文前后词表给 [words] 接在 [previous] 后面的代价（-ln P，越小越常跟在后面），和直接上屏英文补全重排同一张表。
     * 表还没读好、没有前一个词时为 null（照原来的顺序）。
     */
    internal fun englishContextCosts(context: Context, previous: String?, words: List<String>): List<Double>? {
        val lm = englishContext(context) ?: return null
        val before = TypoCorrection.contextKey(previous) ?: return null
        return words.map { lm.cost(before, TypoCorrection.contextKey(it) ?: it.lowercase()).toDouble() }
    }

    internal suspend fun getEnglishKeyboardWords(
        context: Context, prefix: String, topK: Int, completeWords: Boolean = true, englishOptions: Boolean = true,
        previousWord: (suspend () -> String?)? = null,
    ): List<String> = withContext(Dispatchers.Default) {
        if (prefix.isEmpty()) emptyList() else getEnglishAssociations(context, prefix, topK, completeWords, englishOptions, previousWord)
    }

    /** 「拼错时给正确的词」开没开（12-14 起默认开，见 KeyboardInputPreferences.ENGLISH_TYPO_CORRECTION_DEFAULT）。 */
    internal fun typoCorrectionOn(context: Context): Boolean = runCatching {
        com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences.englishTypoCorrectionOn(
            com.kingzcheung.xime.settings.SettingsPreferences.getPrefsPublic(context))
    }.getOrDefault(false)

    /** 这块键盘上量到的键距；还没量到（没显示过键盘、测试里）用 QWERTY。 */
    internal fun keyDistance(): TypoCorrection.KeyDistance = TypoCorrection.KeyDistance { a, b ->
        com.kingzcheung.xime.keyboard.LiveLetterKeys.distance(a, b) ?: TypoCorrection.QWERTY.distance(a, b)
    }

    private val bigramsRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 英文双词表（滑行也用这一份）还没读时在后台读一次；这一次纠正先按词频排，读完后的下一个字母起按上文排。 */
    private fun englishContext(context: Context): TypoCorrection.Context? {
        val loaded = com.kingzcheung.xime.glide.GlideLexicon.loadedBigrams()
        if (loaded != null) return TypoCorrection.Context { previous, word -> loaded.cost(previous, word) }
        if (bigramsRequested.compareAndSet(false, true)) Thread({
            runCatching { com.kingzcheung.xime.glide.GlideLexicon.bigrams(context) }
                .onFailure { Log.w(TAG, "English bigrams could not load", it) }
        }, "cyime-en-bigrams").apply { isDaemon = true }.start()
        return null
    }

    private suspend fun getEnglishAssociations(
        context: Context,
        prefix: String,
        topK: Int,
        completeWords: Boolean = true,
        englishOptions: Boolean = true,
        previousWord: (suspend () -> String?)? = null,
    ): List<String> {
        // Load the English dictionary on its first request, shared by concurrent keystrokes.
        if (topK <= 0) return emptyList()
        val capitalI = englishOptions && prefix == "i" && englishOption(context,
            com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences.ENGLISH_CAPITAL_I_KEY)
        val correcting = englishOptions && typoCorrectionOn(context)
        val spell = correcting && prefix.length >= TypoCorrection.MIN_LENGTH && prefix.all { it in 'a'..'z' || it in 'A'..'Z' }
        if (!completeWords && !spell) return if (capitalI) listOf("I") else emptyList()
        // 打了撇号（what'、don'）：词表里没有撇号，补全从缩写表里找对得上的（what's、don't）。
        if (ApostropheCompletion.APOSTROPHE in prefix) {
            if (!initialize(context)) return emptyList()
            val table = contractions ?: return emptyList()
            return EnglishContractionCompletion.withApostrophe(prefix, table.forms(), topK)
        }
        // 补全按前一个词排（12-14，所有语言同一条：有上文模型用上文）：词表按词频取前 [CONTEXT_POOL] 个补全，
        // 再按双词表 -ln P(词|前一个词) 重排。Brown 语料留出一半（双词表不是用它做的）：想打的词在前 3 个 62.5% → 71.1%，
        // 要打的字母 51.6% → 44.9%。没有前一个词（句首、标点后）、双词表还没读完时照旧按词频。
        // 前一个词每个词只读一次（ImeKeyRouter 按正在打的词缓存）。
        val lm = if (englishOptions) englishContext(context) else null
        val previous = if (lm == null) null else try { previousWord?.invoke() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) { null }
        val before = TypoCorrection.contextKey(previous)
        // 选过的词排前面（[DirectWordLearning]，同中文引擎记住常选的词）：学过的、以打的字母开头的词也放进来一起排。
        val learned = if (englishOptions) DirectWordLearning.counts(context, ENGLISH_LEARNING) else null
        val learnedHere = learned?.startingWith(prefix).orEmpty()
        val scored = if (!initialize(context)) emptyList() else {
            val rerank = (lm != null && before != null) || learnedHere.isNotEmpty()
            val byFrequency = trieEngine?.predict(prefix, if (!rerank) topK else maxOf(topK, CONTEXT_POOL)).orEmpty().map { it.text }
            if (!rerank) byFrequency else {
                val engine = trieEngine
                val pool = (byFrequency + learnedHere.map { WordLexicon.cased(it, prefix) }).distinctBy { it.lowercase() }
                fun base(word: String): Double? = if (lm != null && before != null) lm.cost(before, TypoCorrection.contextKey(word) ?: word.lowercase()).toDouble()
                    else engine?.rankOf(word.lowercase())?.let { TypoCorrection.rankCost(it.second) }
                val ordered = pool.withIndex().sortedWith(compareBy({ (base(it.value) ?: Double.MAX_VALUE / 2) -
                    WordPickCounts.bonus(learned?.count(it.value) ?: 0) }, { it.index })).map { it.value }
                ordered.take(topK)
            }
        }
        val imported = withContext(Dispatchers.IO) {
            try {
                com.kingzcheung.xime.settings.CellDictionaryManager.store(context).englishCompletions(prefix, topK)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "Cannot read imported English words", e)
                emptyList()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Invalid imported dictionary state", e)
                emptyList()
            }
        }
        // 「拼错时给正确的词」（12-14 起默认开）：打的本身不是词时，给只差一处的常用词和拆开的连写词：
        // fime → fine、teh → the、thankyou → thank you、thr → the、ot → of（[TypoCorrection]），按这块键盘上的键距和前一个词排。
        // 还能补全时改正词和补全词放在一起按同一个分数排（thr：the 在 three 前面），不是二选一。
        val hasPrefix = scored.isNotEmpty() || imported.isNotEmpty()
        val bundled = if (!spell) scored else trieEngine?.let { engine ->
                val typed = prefix.lowercase()
                val fixes = TypoCorrection.scored(typed, ENGLISH_LETTERS, limit = minOf(topK, TypoCorrection.LIMIT),
                    previous = previous, context = lm, splits = true, keys = keyDistance(), rank = engine::rankOf)
                if (fixes.isEmpty()) return@let scored
                val cased = fixes.map { (word, cost) -> WordLexicon.cased(word, prefix) to cost }
                if (!completeWords) return@let cased.map { it.first }
                TypoCorrection.merge(scored, cased, topK) { word ->
                    lm?.cost(before, TypoCorrection.contextKey(word) ?: word.lowercase())?.toDouble()
                        ?: engine.rankOf(word.lowercase())?.let { TypoCorrection.rankCost(it.second) }
                }
            } ?: scored
        if (!completeWords && hasPrefix && bundled === scored) return emptyList()
        val words = if (imported.isEmpty() || !completeWords) bundled else
            (bundled.take(1) + imported + bundled.drop(1)).distinctBy { it.lowercase() }.take(topK)
        val table = contractions
        val completed = if (table == null || !completeWords) words else EnglishContractionCompletion.apply(prefix, words, topK) { word ->
            table.display(word).takeIf { it != word } ?: table.offer(word)
        }
        // 「单独的 i 改成 I」（默认关）：只打了一个小写 i 时 I 排第一，不再另给小写 i。
        return if (capitalI)
            (listOf("I") + completed).distinctBy { it.lowercase() }.take(topK)
        else completed
    }

    /** 英文补全的开关；读不到设置（测试里的空 Context）时当关。 */
    private fun englishOption(context: Context, key: String, default: Boolean = false): Boolean = runCatching {
        com.kingzcheung.xime.settings.SettingsPreferences.getPrefsPublic(context).getBoolean(key, default)
    }.getOrDefault(false)
    
    private suspend fun getChineseAssociations(
        context: Context,
        inputText: String,
        topK: Int
    ): List<AssociationCandidate> = withContext(Dispatchers.Default) {
        try {
            if (!AssociationManager.isInitialized()) {
                val initSuccess = withContext(Dispatchers.IO) {
                    AssociationManager.initialize(context)
                }
                if (!initSuccess) {
                    Log.e(TAG, "AssociationManager initialization failed")
                    return@withContext emptyList()
                }
            }
            
            val candidates = AssociationManager.predict(inputText, topK)
            
            candidates
        } catch (e: Exception) {
            Log.e(TAG, "Chinese associations failed", e)
            emptyList()
        }
    }
    
    fun isInitialized(): Boolean = isInitialized
    
    fun isTrieInitialized(): Boolean = trieEngine?.isInitialized() ?: false
    
    fun release() {
        trieEngine?.release()
        trieEngine = null
        contractions = null
        isInitialized = false
    }
}
