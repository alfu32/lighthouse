package a
@Suppress("x") data class A(val x: Int?) {
    fun f(): String = """raw
        $x"""
    // end
}
