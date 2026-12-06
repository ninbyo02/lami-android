package io.github.ninbyo02.lami.tts

import com.atilika.kuromoji.ipadic.Token
import com.atilika.kuromoji.ipadic.Tokenizer

/** Reuse the existing small analyzer; do not load UniDic's 71MB connection matrix on Android. */
internal object JapaneseMorphology {
    private val tokenizer by lazy { Tokenizer() }
    fun tokenize(text: String): List<Token> = synchronized(tokenizer) { tokenizer.tokenize(text) }
}
