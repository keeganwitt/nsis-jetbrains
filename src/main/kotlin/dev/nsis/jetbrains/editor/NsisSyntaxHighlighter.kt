package dev.nsis.jetbrains.editor

import com.intellij.lexer.LayeredLexer
import com.intellij.lexer.LexerBase
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Colors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.tree.IElementType
import dev.nsis.jetbrains.NsisLexer
import dev.nsis.jetbrains.NsisTokens
import dev.nsis.jetbrains.model.NsisCatalog
import dev.nsis.jetbrains.model.NsisIdentifiers
import dev.nsis.jetbrains.psi.NsisTypes
import java.util.Locale

class NsisHighlightLexer : LayeredLexer(object : NsisLexer() {
    override fun getTokenType(): IElementType? {
        val type = super.getTokenType()
        if (type == NsisTypes.WORD) {
            val text = tokenText
            if (text.endsWith(':') && !text.contains("::")) return NsisTokens.LABEL
            val separator = text.indexOf("::")
            if (separator > 0 && separator + 2 < text.length) return NsisTokens.PLUGIN_CALL
            if (text.lowercase(Locale.ROOT) in NsisCatalog.commandNames) return NsisTokens.COMMAND
        }
        if (type == NsisTypes.DIRECTIVE && tokenText.lowercase(Locale.ROOT) !in NsisCatalog.directiveNames) {
            return NsisTypes.WORD
        }
        return type
    }
}) {
    init { registerSelfStoppingLayer(NsisStringLexer(), arrayOf(NsisTypes.STRING, NsisTypes.UNTERMINATED_STRING), emptyArray()) }
}

class NsisStringLexer : LexerBase() {
    private data class Piece(val start: Int, val end: Int, val type: IElementType)
    private var buffer: CharSequence = ""
    private var end = 0
    private var index = 0
    private var pieces = emptyList<Piece>()

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        end = endOffset
        index = 0
        val text = buffer.subSequence(startOffset, endOffset).toString()
        pieces = buildList {
            var plainStart = 0
            var i = 0
            var closingBracesRemain = true
            var closingParensRemain = true
            var closingPercentsRemain = true
            fun emit(start: Int, end: Int, type: IElementType) {
                if (start > plainStart) add(Piece(startOffset + plainStart, startOffset + start, NsisTokens.STRING_TEXT))
                add(Piece(startOffset + start, startOffset + end, type))
                plainStart = end
            }
            while (i < text.length) {
                if (text[i] != '$' || i + 1 == text.length) { i++; continue }
                when (text[i + 1]) {
                    '$' -> { emit(i, i + 2, NsisTokens.ESCAPE); i += 2 }
                    '\\' -> {
                        val end = (i + 3).coerceAtMost(text.length)
                        if (end == i + 3) emit(i, end, NsisTokens.ESCAPE)
                        i = end
                    }
                    '{' -> {
                        if (!closingBracesRemain) { i += 2; continue }
                        val end = text.indexOf('}', i + 2)
                        if (end < 0) { closingBracesRemain = false; i += 2; continue }
                        val name = text.substring(i + 2, end)
                        if (name.isNotBlank() && '$' !in name) emit(i, end + 1, NsisTypes.DEFINE_REF)
                        i = end + 1
                    }
                    '(' -> {
                        if (!closingParensRemain) { i += 2; continue }
                        val end = text.indexOf(')', i + 2)
                        if (end < 0) { closingParensRemain = false; i += 2; continue }
                        val name = text.substring(i + 2, end)
                        if (name.isNotBlank() && '$' !in name) emit(i, end + 1, NsisTypes.LANG_REF)
                        i = end + 1
                    }
                    '%' -> {
                        if (!closingPercentsRemain) { i += 2; continue }
                        val end = text.indexOf('%', i + 2)
                        if (end < 0) { closingPercentsRemain = false; i += 2; continue }
                        val name = text.substring(i + 2, end)
                        if (name.isNotBlank() && '$' !in name) emit(i, end + 1, NsisTypes.VARIABLE)
                        i = end + 1
                    }
                    else -> {
                        var end = i + 1
                        while (end < text.length && NsisIdentifiers.isVariablePart(text[end])) end++
                        if (end > i + 1) emit(i, end, NsisTypes.VARIABLE)
                        i = maxOf(end, i + 2)
                    }
                }
            }
            if (plainStart < text.length) add(Piece(startOffset + plainStart, endOffset, NsisTokens.STRING_TEXT))
        }
    }
    override fun getState() = 0
    override fun getTokenType() = pieces.getOrNull(index)?.type
    override fun getTokenStart() = pieces.getOrNull(index)?.start ?: end
    override fun getTokenEnd() = pieces.getOrNull(index)?.end ?: end
    override fun advance() { index++ }
    override fun getBufferSequence() = buffer
    override fun getBufferEnd() = end
}

class NsisSyntaxHighlighter : SyntaxHighlighterBase() {
    override fun getHighlightingLexer() = NsisHighlightLexer()
    override fun getTokenHighlights(type: IElementType): Array<TextAttributesKey> = pack(when (type) {
        NsisTokens.COMMAND -> COMMAND
        NsisTokens.PLUGIN_CALL -> PLUGIN_CALL
        NsisTypes.DIRECTIVE -> DIRECTIVE
        NsisTypes.VARIABLE -> VARIABLE
        NsisTypes.DEFINE_REF, NsisTypes.LANG_REF -> DEFINE
        NsisTokens.LABEL -> LABEL
        NsisTypes.STRING, NsisTypes.UNTERMINATED_STRING, NsisTokens.STRING_TEXT -> STRING
        NsisTokens.ESCAPE -> ESCAPE
        NsisTokens.LINE_COMMENT -> COMMENT
        NsisTokens.BLOCK_COMMENT, NsisTokens.UNTERMINATED_COMMENT -> BLOCK_COMMENT
        else -> null
    })

    companion object {
        val COMMAND = TextAttributesKey.createTextAttributesKey("NSIS.COMMAND", Colors.KEYWORD)
        val PLUGIN_CALL = TextAttributesKey.createTextAttributesKey("NSIS.PLUGIN_CALL", Colors.STATIC_METHOD)
        val DIRECTIVE = TextAttributesKey.createTextAttributesKey("NSIS.DIRECTIVE", Colors.METADATA)
        val VARIABLE = TextAttributesKey.createTextAttributesKey("NSIS.VARIABLE", Colors.INSTANCE_FIELD)
        val DEFINE = TextAttributesKey.createTextAttributesKey("NSIS.DEFINE", Colors.CONSTANT)
        val LABEL = TextAttributesKey.createTextAttributesKey("NSIS.LABEL", Colors.LABEL)
        val STRING = TextAttributesKey.createTextAttributesKey("NSIS.STRING", Colors.STRING)
        val ESCAPE = TextAttributesKey.createTextAttributesKey("NSIS.ESCAPE", Colors.VALID_STRING_ESCAPE)
        val COMMENT = TextAttributesKey.createTextAttributesKey("NSIS.COMMENT", Colors.LINE_COMMENT)
        val BLOCK_COMMENT = TextAttributesKey.createTextAttributesKey("NSIS.BLOCK_COMMENT", Colors.BLOCK_COMMENT)
    }
}

class NsisSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?) = NsisSyntaxHighlighter()
}
