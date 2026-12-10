package dev.nsis.jetbrains.editor

import com.intellij.codeInsight.editorActions.SimpleTokenSetQuoteHandler
import com.intellij.icons.AllIcons
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.lang.ASTNode
import com.intellij.lang.Commenter
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter
import dev.nsis.jetbrains.NsisFile
import dev.nsis.jetbrains.NsisFileType
import dev.nsis.jetbrains.NsisTokens
import dev.nsis.jetbrains.model.NsisBlock
import dev.nsis.jetbrains.model.NsisLine
import dev.nsis.jetbrains.model.NsisModel
import dev.nsis.jetbrains.model.NsisSymbol
import dev.nsis.jetbrains.model.SymbolKind
import dev.nsis.jetbrains.psi.NsisStatement
import dev.nsis.jetbrains.psi.NsisTypes
import javax.swing.Icon

class NsisCommenter : Commenter {
    override fun getLineCommentPrefix() = ";"
    override fun getBlockCommentPrefix() = "/*"
    override fun getBlockCommentSuffix() = "*/"
    override fun getCommentedBlockCommentPrefix(): String? = null
    override fun getCommentedBlockCommentSuffix(): String? = null
}

class NsisQuoteHandler : SimpleTokenSetQuoteHandler(NsisTypes.STRING, NsisTypes.UNTERMINATED_STRING)

class NsisFoldingBuilder : FoldingBuilderEx() {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val file = root as? NsisFile ?: return emptyArray()
        val model = NsisModel.get(file)
        val descriptors = mutableListOf<FoldingDescriptor>()
        fun addRegion(node: ASTNode, start: Int, end: Int) {
            if (start < end && document.getLineNumber(start) < document.getLineNumber(end)) {
                descriptors.add(FoldingDescriptor(node, TextRange(start, end)))
            }
        }
        for (block in model.blocks) {
            val closing = block.closing ?: continue
            addRegion(block.opening.element.node, block.opening.element.textRange.endOffset, closing.offset)
        }
        val extraStack = mutableListOf<Pair<NsisLine, String>>()
        for (line in model.lines) {
            ProgressManager.checkCanceled()
            val expectedEnd = extraOpenings[line.command]
            if (expectedEnd != null) {
                extraStack.add(line to expectedEnd)
                continue
            }
            val closingKind = when (line.command) {
                "${'$'}{loopwhile}", "${'$'}{loopuntil}" -> "${'$'}{loop}"
                else -> line.command.takeIf { it in extraEndings }
            } ?: continue
            val matchIndex = extraStack.indexOfLast { it.second == closingKind }
            if (matchIndex >= 0) {
                val (opening, _) = extraStack.removeAt(matchIndex)
                addRegion(opening.element.node, opening.element.textRange.endOffset, line.offset)
            }
        }
        PsiTreeUtil.findChildrenOfType(file, PsiComment::class.java).forEach { comment ->
            if (comment.node.elementType == NsisTokens.BLOCK_COMMENT) {
                val range = comment.textRange
                addRegion(comment.node, range.startOffset, range.endOffset)
            }
        }
        return descriptors.toTypedArray()
    }
    override fun getPlaceholderText(node: ASTNode) = if (node.elementType == NsisTokens.BLOCK_COMMENT) "/* … */" else " … "
    override fun isCollapsedByDefault(node: ASTNode) = false

    companion object {
        private val extraOpenings = mapOf(
            "!if" to "!endif", "!ifdef" to "!endif", "!ifndef" to "!endif",
            "!ifmacrodef" to "!endif", "!ifmacrondef" to "!endif",
            "${'$'}{if}" to "${'$'}{endif}", "${'$'}{ifnot}" to "${'$'}{endif}", "${'$'}{unless}" to "${'$'}{endif}",
            "${'$'}{select}" to "${'$'}{endselect}", "${'$'}{switch}" to "${'$'}{endswitch}",
            "${'$'}{while}" to "${'$'}{endwhile}", "${'$'}{for}" to "${'$'}{next}", "${'$'}{foreach}" to "${'$'}{next}",
            "${'$'}{do}" to "${'$'}{loop}", "${'$'}{dowhile}" to "${'$'}{loop}", "${'$'}{dountil}" to "${'$'}{loop}"
        )
        private val extraEndings = extraOpenings.values.toSet()
    }
}

class NsisStructureViewFactory : PsiStructureViewFactory {
    override fun getStructureViewBuilder(psiFile: PsiFile): StructureViewBuilder = object : TreeBasedStructureViewBuilder() {
        override fun createStructureViewModel(editor: Editor?) = StructureViewModelBase(psiFile, editor, NsisStructureElement(psiFile, psiFile.name))
            .withSuitableClasses(NsisStatement::class.java)
    }
}

class NsisStructureElement(
    private val element: PsiElement,
    private val title: String,
    private val icon: Icon = NsisFileType.icon,
    private val childBlocks: List<NsisStructureElement> = emptyList()
) : StructureViewTreeElement {
    override fun getValue(): PsiElement = element
    override fun navigate(requestFocus: Boolean) { (element as? Navigatable)?.navigate(requestFocus) }
    override fun canNavigate() = (element as? Navigatable)?.canNavigate() == true
    override fun canNavigateToSource() = (element as? Navigatable)?.canNavigateToSource() == true
    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText() = title
        override fun getLocationString(): String? = null
        override fun getIcon(unused: Boolean) = icon
    }
    override fun getChildren(): Array<StructureViewTreeElement> {
        val file = element as? NsisFile ?: return childBlocks.toTypedArray()
        val blocks = NsisModel.get(file).blocks.filter { it.kind in structureKinds }
        return buildTree(blocks, 0, file.textLength).toTypedArray()
    }

    private fun buildTree(blocks: List<NsisBlock>, start: Int, end: Int): List<NsisStructureElement> {
        val result = mutableListOf<NsisStructureElement>()
        var cursor = start
        for (block in blocks) {
            if (block.opening.offset < cursor || block.opening.offset >= end) continue
            val blockEnd = block.range.endOffset.coerceAtMost(end)
            val nested = if (block.kind in containerKinds) buildTree(blocks, block.opening.offset + 1, blockEnd) else emptyList()
            result.add(NsisStructureElement(block.opening.element, "${block.kind.removePrefix("!")} ${block.name}", blockIcon(block.kind), nested))
            cursor = blockEnd
        }
        return result
    }

    companion object {
        private val structureKinds = setOf("function", "section", "sectiongroup", "subsection", "pageex", "!macro")
        private val containerKinds = setOf("sectiongroup", "subsection")
        private fun blockIcon(kind: String): Icon = when (kind) {
            "function" -> AllIcons.Nodes.Function
            "sectiongroup", "subsection" -> AllIcons.Nodes.Folder
            "section" -> AllIcons.Nodes.Module
            "pageex" -> AllIcons.Nodes.Class
            "!macro" -> AllIcons.Nodes.Template
            else -> NsisFileType.icon
        }
    }
}

class NsisGoToSymbolContributor : ChooseByNameContributorEx {
    override fun processNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?) {
        val project = scope.project ?: return
        val manager = PsiManager.getInstance(project)
        for (virtualFile in FileTypeIndex.getFiles(NsisFileType, scope)) {
            ProgressManager.checkCanceled()
            val file = manager.findFile(virtualFile) as? NsisFile ?: continue
            for (symbol in NsisModel.get(file).symbols) {
                if (symbol.scope != null) continue
                if (!processor.process(symbol.name)) return
            }
        }
    }

    override fun processElementsWithName(name: String, processor: Processor<in NavigationItem>, parameters: FindSymbolParameters) {
        val manager = PsiManager.getInstance(parameters.project)
        for (virtualFile in FileTypeIndex.getFiles(NsisFileType, parameters.searchScope)) {
            ProgressManager.checkCanceled()
            val file = manager.findFile(virtualFile) as? NsisFile ?: continue
            for (symbol in NsisModel.get(file).symbols) {
                if (symbol.scope != null || symbol.name != name) continue
                if (!processor.process(NsisSymbolNavigationItem(symbol, file.name))) return
            }
        }
    }
}

private class NsisSymbolNavigationItem(private val symbol: NsisSymbol, private val fileName: String) : NavigationItem {
    override fun getName() = symbol.name
    override fun navigate(requestFocus: Boolean) { (symbol.element as? Navigatable)?.navigate(requestFocus) }
    override fun canNavigate() = (symbol.element as? Navigatable)?.canNavigate() == true
    override fun canNavigateToSource() = (symbol.element as? Navigatable)?.canNavigateToSource() == true
    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText() = symbol.name
        override fun getLocationString() = fileName
        override fun getIcon(unused: Boolean): Icon = when (symbol.kind) {
            SymbolKind.FUNCTION -> AllIcons.Nodes.Function
            SymbolKind.MACRO -> AllIcons.Nodes.Template
            SymbolKind.DEFINE -> AllIcons.Nodes.Constant
            SymbolKind.VARIABLE -> AllIcons.Nodes.Variable
            SymbolKind.LANG_STRING -> AllIcons.Nodes.Property
            SymbolKind.LABEL -> AllIcons.Nodes.Tag
        }
    }
}
