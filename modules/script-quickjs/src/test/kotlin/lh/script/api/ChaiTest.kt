package lh.script.api

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import lh.script.api.Fixtures.run

/** Behavioral tests of the bundled chai-compatible library. Each case: expression that must pass, or must fail with a message. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChaiTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()

    private val prelude = "const { expect, assert } = chai;\n"

    private fun passes(vararg exprs: String) {
        val script = prelude + exprs.mapIndexed { i, e -> "lh.test(${kotlinx.serialization.json.JsonPrimitive("$i: $e")}, () => { $e });" }.joinToString("\n")
        val o = run(script)
        assertTrue(o.ok, o.error.toString())
        val bad = o.tests.filter { !it.passed }
        assertTrue(bad.isEmpty(), "failing assertions that should pass:\n" + bad.joinToString("\n") { "${it.name} -> ${it.error}" })
        assertEquals(exprs.size, o.tests.size)
    }

    private fun fails(expr: String, message: String) {
        val o = run(prelude + "lh.test('x', () => { $expr });")
        val t = o.tests.single()
        assertTrue(!t.passed, "expected failure: $expr")
        assertEquals("AssertionError: $message", t.error, "for: $expr")
    }

    @Test fun equalityAndTypes() = passes(
        "expect(1).to.equal(1)", "expect('a').to.eq('a')", "expect({a:1}).to.eql({a:1})", "expect({a:1}).to.deep.equal({a:1})", "expect([1,[2]]).to.eql([1,[2]])",
        "expect({a:1}).to.not.equal({a:1})", "expect(1).to.not.equal(2)", "expect(NaN).to.be.NaN", "expect(null).to.be.null", "expect(undefined).to.be.undefined",
        "expect(true).to.be.true", "expect(false).to.be.false", "expect(1).to.be.ok", "expect(0).to.not.be.ok", "expect('x').to.exist", "expect(null).to.not.exist",
        "expect('s').to.be.a('string')", "expect(1).to.be.a('number')", "expect([]).to.be.an('array')", "expect({}).to.be.an('object')", "expect(null).to.be.a('null')",
        "expect(()=>1).to.be.a('function')", "expect(new Date()).to.be.a('date')", "expect(/x/).to.be.a('regexp')", "expect(new Map()).to.be.a('map')",
        "expect(new Date(5)).to.eql(new Date(5))", "expect(new Set([1,2])).to.eql(new Set([2,1]))", "expect(new Map([[1,{a:1}]])).to.eql(new Map([[1,{a:1}]]))",
    )

    @Test fun comparisons() = passes(
        "expect(5).to.be.above(3)", "expect(5).to.be.gt(3)", "expect(5).to.be.at.least(5)", "expect(5).to.be.below(9)", "expect(5).to.be.at.most(5)", "expect(5).to.be.within(1,10)",
        "expect(5).to.not.be.above(5)", "expect(1.5).to.be.closeTo(1, 0.6)", "expect(5).to.be.oneOf([1,5])", "expect('a').to.satisfy(s => s === 'a')",
    )

    @Test fun stringsArraysObjects() = passes(
        "expect('foobar').to.include('oba')", "expect('foobar').to.contain('foo')", "expect('foobar').to.match(/^foo/)", "expect('foobar').to.have.string('bar')", "expect('foobar').to.have.lengthOf(6)",
        "expect([1,2,3]).to.include(2)", "expect([1,2,3]).to.have.length(3)", "expect([1,2,3]).to.have.length.above(2)", "expect([1,2,3]).to.have.lengthOf.at.most(3)", "expect([]).to.be.empty", "expect('').to.be.empty", "expect({}).to.be.empty",
        "expect([1,2,3]).to.not.include(4)", "expect([{a:1}]).to.deep.include({a:1})", "expect({a:1,b:2}).to.include({a:1})", "expect({a:1,b:2}).to.have.property('a')", "expect({a:1}).to.have.property('a', 1)",
        "expect({a:{b:[5]}}).to.have.nested.property('a.b[0]', 5)", "expect({a:1}).to.have.own.property('a')", "expect({a:1}).to.not.have.property('z')",
        "expect({a:1,b:2}).to.have.all.keys('a','b')", "expect({a:1,b:2}).to.have.any.keys('a','z')", "expect({a:1,b:2}).to.contain.keys('a')", "expect({a:1,b:2}).to.have.keys(['a','b'])",
        "expect([1,2,3]).to.have.members([3,2,1])", "expect([1,2,3]).to.include.members([1,2])", "expect([1,2,3]).to.have.ordered.members([1,2,3])", "expect([{a:1}]).to.have.deep.members([{a:1}])",
        "expect(new Set([1])).to.include(1)", "expect(new Map([['k',1]])).to.have.keys('k')", "expect({a:{b:1}}).to.have.property('a').that.has.property('b', 1)",
        "expect([1,2]).to.have.lengthOf(2).and.include(1)", "expect(5).to.be.a('number').and.be.above(1).and.not.equal(6)",
    )

    @Test fun functionsAndErrors() = passes(
        "expect(() => { throw new Error('x'); }).to.throw()", "expect(() => { throw new TypeError('bad'); }).to.throw(TypeError)", "expect(() => { throw new Error('bad input'); }).to.throw('bad')",
        "expect(() => { throw new Error('bad input'); }).to.throw(/bad/)", "expect(() => { throw new TypeError('bad'); }).to.throw(TypeError, 'bad')", "expect(() => 1).to.not.throw()", "expect([]).to.be.an.instanceof(Array)",
        "expect({ f() {} }).to.respondTo('f')",
    )

    @Test fun assertStyle() = passes(
        "assert.equal(1, 1)", "assert.strictEqual('a', 'a')", "assert.deepEqual({a:[1]}, {a:[1]})", "assert.isTrue(true)", "assert.isFalse(false)", "assert.isNull(null)", "assert.isDefined(1)", "assert.isString('s')",
        "assert.isNumber(1)", "assert.isArray([])", "assert.isObject({})", "assert.isFunction(()=>1)", "assert.include([1,2], 2)", "assert.property({a:1}, 'a')", "assert.lengthOf([1,2], 2)", "assert.isAbove(2, 1)",
        "assert.isBelow(1, 2)", "assert.match('abc', /b/)", "assert.throws(() => { throw new Error('e'); })", "assert.notEqual(1, 2)", "assert.exists(1)", "assert.sameMembers([1,2],[2,1])", "assert.isOk(1)", "assert.typeOf('x', 'string')", "assert.closeTo(1.01, 1, 0.1)",
        "assert(true)", "assert.isEmpty([])", "assert.oneOf(1, [1,2])",
    )

    @Test fun failureMessagesMatchChai() {
        fails("expect(1).to.equal(2)", "expected 1 to equal 2")
        fails("expect(1).to.not.equal(1)", "expected 1 to not equal 1")
        fails("expect('a').to.equal('b')", "expected 'a' to equal 'b'")
        fails("expect({a:1}).to.eql({a:2})", "expected { a: 1 } to deeply equal { a: 2 }")
        fails("expect([1,2]).to.have.lengthOf(3)", "expected [ 1, 2 ] to have a length of 3 but got 2")
        fails("expect([1,2]).to.have.length.above(5)", "expected [ 1, 2 ] to have a length above 5 but got 2")
        fails("expect(1).to.be.above(5)", "expected 1 to be above 5")
        fails("expect(null).to.be.true", "expected null to be true")
        fails("expect('x').to.be.a('number')", "expected 'x' to be a number")
        fails("expect([]).to.be.an('object')", "expected [] to be an object")
        fails("expect({a:1}).to.have.property('b')", "expected { a: 1 } to have property 'b'")
        fails("expect({a:1}).to.have.property('a', 2)", "expected { a: 1 } to have property 'a' of 2, but got 1")
        fails("expect([1]).to.include(2)", "expected [ 1 ] to include 2")
        fails("expect('abc').to.include('z')", "expected 'abc' to include 'z'")
        fails("expect('abc').to.match(/z/)", "expected 'abc' to match /z/")
        fails("expect(undefined).to.exist", "expected undefined to exist")
        fails("expect([1]).to.be.empty", "expected [ 1 ] to be empty")
        fails("expect(() => 1).to.throw()", "expected [Function] to throw an error")
        fails("expect(1, 'custom').to.equal(2)", "custom: expected 1 to equal 2")
        fails("assert.equal(1, 2)", "expected 1 to equal 2")
        fails("assert.isTrue(false)", "expected false to be true")
    }

    @Test fun shouldInterfaceWorksAfterChaiShould() = passes(
        "chai.should(); (5).should.equal(5)", "chai.should(); ({a:1}).should.have.property('a')", "chai.should(); 'abc'.should.be.a('string')",
    )
}
