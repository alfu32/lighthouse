package lh.graphql

import graphql.schema.GraphQLArgument
import graphql.schema.GraphQLDirective
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLFieldsContainer
import graphql.schema.GraphQLInputObjectType
import graphql.schema.GraphQLInputType
import graphql.schema.GraphQLList
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLType
import graphql.schema.GraphQLTypeUtil

/** Nesting context while scanning a (possibly incomplete) document. */
internal sealed interface Ctx
internal class Sel(val type: GraphQLType?) : Ctx
internal class Args(val field: GraphQLFieldDefinition?, val directive: GraphQLDirective?) : Ctx { val used = HashSet<String>() }
internal class VarDefs : Ctx
internal class ObjVal(val inputType: GraphQLInputObjectType?) : Ctx { val used = HashSet<String>() }
internal class ListVal(val elemType: GraphQLInputType?) : Ctx

internal class Analysis(
    val stack: List<Ctx>,
    val prev: Tok?,
    val prev2: Tok?,
    val afterSpread: Boolean,
    val afterOn: Boolean,
    val afterAt: Boolean,
    val afterDollar: Boolean,
    val docKeyword: String?,
)

/** What kind of thing the cursor (or hovered token) is at. */
internal sealed interface Pos {
    data object Doc : Pos
    data object FragmentOn : Pos
    data object Spread : Pos
    data class Fields(val type: GraphQLType?) : Pos
    data class CompositeTypes(val any: Boolean = true) : Pos
    data object InputTypes : Pos
    data object Directives : Pos
    data object Variables : Pos
    data class ArgNames(val args: List<GraphQLArgument>, val used: Set<String>, val owner: String) : Pos
    data class InputFields(val type: GraphQLInputObjectType, val used: Set<String>) : Pos
    data class Value(val expected: GraphQLInputType?) : Pos
    data object None : Pos
}

internal object Analyzer {
    fun fieldOf(type: GraphQLType?, name: String): GraphQLFieldDefinition? =
        (type as? GraphQLFieldsContainer)?.getFieldDefinition(name)

    private fun unwrapped(t: GraphQLType?): GraphQLType? = t?.let { GraphQLTypeUtil.unwrapAll(it) }

    private fun expectedValueType(top: Ctx?, prev: Tok?, prev2: Tok?): GraphQLInputType? = when (top) {
        is Args -> if (prev?.text == ":" && prev2 != null) (top.field?.getArgument(prev2.text) ?: top.directive?.getArgument(prev2.text))?.type else null
        is ObjVal -> if (prev?.text == ":" && prev2 != null) top.inputType?.getFieldDefinition(prev2.text)?.type else null
        is ListVal -> top.elemType
        else -> null
    }

    /** Scan [toks] (all tokens strictly before the point of interest) and return the nesting state at its end. */
    fun analyze(schema: GraphQLSchema, toks: List<Tok>): Analysis {
        val stack = ArrayList<Ctx>()
        var pendingType: GraphQLType? = null
        var pendingField: GraphQLFieldDefinition? = null
        var pendingDirective: GraphQLDirective? = null
        var pendingIsField = false
        var afterSpread = false
        var afterOn = false
        var afterAt = false
        var afterDollar = false
        var docKeyword: String? = null

        for ((idx, t) in toks.withIndex()) {
            val top = stack.lastOrNull()
            val prev = toks.getOrNull(idx - 1)
            val prev2 = toks.getOrNull(idx - 2)
            if (t.type == TokType.NAME) {
                when {
                    afterAt -> { afterAt = false; pendingDirective = schema.getDirective(t.text) }
                    afterDollar -> afterDollar = false
                    afterOn -> { afterOn = false; pendingType = schema.getType(t.text) }
                    afterSpread -> { afterSpread = false; if (t.text == "on") afterOn = true }
                    top == null -> when (t.text) {
                        "query" -> { docKeyword = "query"; pendingType = schema.queryType }
                        "mutation" -> { docKeyword = "mutation"; pendingType = schema.mutationType }
                        "subscription" -> { docKeyword = "subscription"; pendingType = schema.subscriptionType }
                        "fragment" -> docKeyword = "fragment"
                        "on" -> if (docKeyword == "fragment") afterOn = true
                    }
                    top is Sel -> { pendingField = fieldOf(top.type, t.text); pendingIsField = true; pendingDirective = null }
                    top is Args -> if (prev?.text != ":") top.used += t.text
                    top is ObjVal -> if (prev?.text != ":") top.used += t.text
                    else -> {}
                }
                continue
            }
            if (t.type != TokType.PUNCT) continue
            if (t.text != "...") { if (afterSpread && t.text != "{" && t.text != "@") afterSpread = false }
            when (t.text) {
                "..." -> { afterSpread = true; pendingField = null; pendingIsField = false }
                "@" -> { afterAt = true; afterSpread = false }
                "$" -> afterDollar = true
                ":" -> if (top is Sel) pendingField = null
                "{" -> {
                    afterSpread = false
                    if (top is Args || top is ObjVal || top is ListVal || top is VarDefs) {
                        val expected = expectedValueType(top, prev, prev2)
                        val named = expected?.let { GraphQLTypeUtil.unwrapAll(it) }
                        stack += ObjVal(named as? GraphQLInputObjectType)
                    } else {
                        val type = pendingType
                            ?: if (pendingIsField) pendingField?.let { unwrapped(it.type) }
                            else if (top is Sel) top.type
                            else if (top == null) schema.queryType else null
                        stack += Sel(type)
                    }
                    pendingType = null; pendingField = null; pendingIsField = false; pendingDirective = null; docKeyword = if (top == null) null else docKeyword
                }
                "}" -> {
                    if (top is Sel || top is ObjVal) stack.removeAt(stack.lastIndex)
                    pendingField = null; pendingIsField = false; pendingType = null; pendingDirective = null
                    if (stack.isEmpty()) docKeyword = null
                }
                "(" -> when {
                    pendingDirective != null -> stack += Args(null, pendingDirective)
                    top == null -> stack += VarDefs()
                    top is Sel -> stack += Args(pendingField, null)
                    else -> stack += Args(null, null)
                }
                ")" -> { if (top is Args || top is VarDefs) stack.removeAt(stack.lastIndex); pendingDirective = null }
                "[" -> if (top !is VarDefs) {
                    val expected = expectedValueType(top, prev, prev2)?.let { GraphQLTypeUtil.unwrapNonNull(it) }
                    stack += ListVal((expected as? GraphQLList)?.wrappedType as? GraphQLInputType)
                }
                "]" -> if (top is ListVal) stack.removeAt(stack.lastIndex)
            }
        }
        return Analysis(stack, toks.lastOrNull(), toks.getOrNull(toks.size - 2), afterSpread, afterOn, afterAt, afterDollar, docKeyword)
    }

    fun classify(schema: GraphQLSchema, a: Analysis): Pos {
        if (a.afterAt) return Pos.Directives
        if (a.afterDollar) return Pos.Variables
        if (a.afterOn) return Pos.CompositeTypes()
        if (a.afterSpread) return Pos.Spread
        val top = a.stack.lastOrNull()
        val prevIsColon = a.prev?.text == ":"
        return when (top) {
            null -> when {
                a.docKeyword == null -> Pos.Doc
                a.docKeyword == "fragment" && a.prev?.type == TokType.NAME && a.prev2?.text == "fragment" -> Pos.FragmentOn
                else -> Pos.None
            }
            is Sel -> Pos.Fields(top.type)
            is Args -> if (prevIsColon) Pos.Value(expectedValueType(top, a.prev, a.prev2))
            else Pos.ArgNames(top.field?.arguments ?: top.directive?.arguments ?: emptyList(), top.used,
                top.field?.name?.let { "field $it" } ?: top.directive?.name?.let { "directive @$it" } ?: "")
            is ObjVal -> if (prevIsColon) Pos.Value(expectedValueType(top, a.prev, a.prev2))
            else top.inputType?.let { Pos.InputFields(it, top.used) } ?: Pos.None
            is ListVal -> Pos.Value(top.elemType)
            is VarDefs -> if (prevIsColon || a.prev?.text == "[") Pos.InputTypes else Pos.None
        }
    }
}
