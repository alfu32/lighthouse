package lh.soap

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WsdlTest {
    companion object {
        val SHOP_WSDL = """
<wsdl:definitions name="Shop" targetNamespace="urn:shop" xmlns:wsdl="http://schemas.xmlsoap.org/wsdl/" xmlns:soap="http://schemas.xmlsoap.org/wsdl/soap/"
    xmlns:soap12="http://schemas.xmlsoap.org/wsdl/soap12/" xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:tns="urn:shop">
  <wsdl:types>
    <xs:schema targetNamespace="urn:shop" elementFormDefault="qualified">
      <xs:simpleType name="Currency"><xs:restriction base="xs:string"><xs:enumeration value="EUR"/><xs:enumeration value="USD"/></xs:restriction></xs:simpleType>
      <xs:complexType name="Item">
        <xs:sequence>
          <xs:element name="sku" type="xs:string"/>
          <xs:element name="qty" type="xs:int"/>
          <xs:element name="note" type="xs:string" minOccurs="0"/>
          <xs:element name="child" type="tns:Item" minOccurs="0"/>
        </xs:sequence>
      </xs:complexType>
      <xs:element name="GetPrice">
        <xs:complexType><xs:sequence>
          <xs:element name="item" type="tns:Item" maxOccurs="unbounded"/>
          <xs:element name="currency" type="tns:Currency"/>
          <xs:element name="gross" type="xs:boolean"/>
          <xs:element name="at" type="xs:dateTime"/>
        </xs:sequence></xs:complexType>
      </xs:element>
      <xs:element name="GetPriceResponse"><xs:complexType><xs:sequence><xs:element name="price" type="xs:decimal"/></xs:sequence></xs:complexType></xs:element>
    </xs:schema>
  </wsdl:types>
  <wsdl:message name="GetPriceIn"><wsdl:part name="parameters" element="tns:GetPrice"/></wsdl:message>
  <wsdl:message name="GetPriceOut"><wsdl:part name="parameters" element="tns:GetPriceResponse"/></wsdl:message>
  <wsdl:message name="AddIn"><wsdl:part name="a" type="xs:int"/><wsdl:part name="b" type="xs:int"/></wsdl:message>
  <wsdl:message name="AddOut"><wsdl:part name="sum" type="xs:int"/></wsdl:message>
  <wsdl:portType name="ShopPort">
    <wsdl:operation name="GetPrice"><wsdl:documentation>Price of a basket.</wsdl:documentation><wsdl:input message="tns:GetPriceIn"/><wsdl:output message="tns:GetPriceOut"/></wsdl:operation>
  </wsdl:portType>
  <wsdl:portType name="CalcPort">
    <wsdl:operation name="Add"><wsdl:input message="tns:AddIn"/><wsdl:output message="tns:AddOut"/></wsdl:operation>
  </wsdl:portType>
  <wsdl:binding name="ShopSoap11" type="tns:ShopPort">
    <soap:binding style="document" transport="http://schemas.xmlsoap.org/soap/http"/>
    <wsdl:operation name="GetPrice"><soap:operation soapAction="urn:shop#GetPrice"/><wsdl:input><soap:body use="literal"/></wsdl:input><wsdl:output><soap:body use="literal"/></wsdl:output></wsdl:operation>
  </wsdl:binding>
  <wsdl:binding name="ShopSoap12" type="tns:ShopPort">
    <soap12:binding style="document" transport="http://schemas.xmlsoap.org/soap/http"/>
    <wsdl:operation name="GetPrice"><soap12:operation soapAction="urn:shop#GetPrice12"/><wsdl:input><soap12:body use="literal"/></wsdl:input><wsdl:output><soap12:body use="literal"/></wsdl:output></wsdl:operation>
  </wsdl:binding>
  <wsdl:binding name="CalcRpc" type="tns:CalcPort">
    <soap:binding style="rpc" transport="http://schemas.xmlsoap.org/soap/http"/>
    <wsdl:operation name="Add"><soap:operation soapAction=""/><wsdl:input><soap:body use="literal" namespace="urn:calc"/></wsdl:input><wsdl:output><soap:body use="literal" namespace="urn:calc"/></wsdl:output></wsdl:operation>
  </wsdl:binding>
  <wsdl:service name="ShopService">
    <wsdl:port name="Shop11" binding="tns:ShopSoap11"><soap:address location="http://127.0.0.1:8080/shop"/></wsdl:port>
    <wsdl:port name="Shop12" binding="tns:ShopSoap12"><soap12:address location="http://127.0.0.1:8080/shop12"/></wsdl:port>
    <wsdl:port name="Calc" binding="tns:CalcRpc"><soap:address location="http://127.0.0.1:8080/calc"/></wsdl:port>
    <wsdl:port name="HttpGetOnly" binding="tns:Missing"><http:address xmlns:http="http://schemas.xmlsoap.org/wsdl/http/" location="http://x"/></wsdl:port>
  </wsdl:service>
</wsdl:definitions>""".trimIndent()
    }

    private val svc = SoapSchemaService()

    @Test fun `lists the operations of every soap port`() {
        val ops = svc.load(SHOP_WSDL)
        assertEquals(listOf("Shop11/GetPrice/1.1", "Shop12/GetPrice/1.2", "Calc/Add/1.1"), ops.map { "${it.port}/${it.name}/${it.version}" })
        val op = ops[0]
        assertEquals("ShopService", op.service); assertEquals("http://127.0.0.1:8080/shop", op.address)
        assertEquals("urn:shop#GetPrice", op.action); assertEquals("document", op.style); assertEquals("Price of a basket.", op.documentation)
        assertEquals("urn:shop#GetPrice12", ops[1].action); assertEquals("rpc", ops[2].style)
    }

    @Test fun `document literal sample follows the schema with typed placeholders`() {
        val body = svc.load(SHOP_WSDL)[0].sampleBody
        val root = SoapXml.parse(body).documentElement
        assertEquals("GetPrice", root.localName); assertEquals("urn:shop", root.namespaceURI)
        fun text(name: String) = root.getElementsByTagNameNS("urn:shop", name).item(0).textContent
        assertEquals("?", text("sku")); assertEquals("0", text("qty")); assertEquals("EUR", text("currency"))
        assertEquals("false", text("gross")); assertEquals("2000-01-01T00:00:00Z", text("at"))
        assertTrue(body.contains("<!--Optional:-->") && body.contains("<!--Zero or more repetitions:-->"))
        assertEquals(1, root.getElementsByTagNameNS("urn:shop", "sku").length, "the recursive Item type is expanded once")
    }

    @Test fun `rpc sample wraps the parts in the operation element`() {
        val op = svc.load(SHOP_WSDL)[2]
        assertEquals("""<m:Add xmlns:m="urn:calc"><a>0</a><b>0</b></m:Add>""", op.sampleBody)
        val env = SoapXml.parse(op.sampleEnvelope()).documentElement
        assertEquals(SoapXml.NS_SOAP11, env.namespaceURI)
        val spec = svc.load(SHOP_WSDL)[1].toSpec()
        assertEquals("1.2", spec.version); assertEquals("http://127.0.0.1:8080/shop12", spec.url)
    }

    @Test fun `schema imports resolve from local files only`() {
        val dir = Files.createTempDirectory("lh-wsdl")
        try {
            Files.writeString(dir.resolve("types.xsd"), """<xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" targetNamespace="urn:t"><xs:element name="Ping"><xs:complexType><xs:sequence><xs:element name="id" type="xs:long"/></xs:sequence></xs:complexType></xs:element></xs:schema>""")
            val wsdl = """<definitions xmlns="http://schemas.xmlsoap.org/wsdl/" xmlns:soap="http://schemas.xmlsoap.org/wsdl/soap/" xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:t="urn:t" targetNamespace="urn:t">
  <types><xs:schema><xs:import namespace="urn:t" schemaLocation="types.xsd"/><xs:import namespace="urn:remote" schemaLocation="http://127.0.0.1:1/never-fetched.xsd"/></xs:schema></types>
  <message name="In"><part name="p" element="t:Ping"/></message>
  <portType name="P"><operation name="Ping"><input message="t:In"/></operation></portType>
  <binding name="B" type="t:P"><soap:binding transport="http://schemas.xmlsoap.org/soap/http"/><operation name="Ping"><soap:operation soapAction="ping"/><input><soap:body use="literal"/></input></operation></binding>
  <service name="S"><port name="P1" binding="t:B"><soap:address location="http://h/p"/></port></service>
</definitions>"""
            Files.writeString(dir.resolve("svc.wsdl"), wsdl)
            assertEquals("""<m:Ping xmlns:m="urn:t"><id>0</id></m:Ping>""", svc.loadFile(dir.resolve("svc.wsdl")).single().sampleBody)
            assertEquals("""<m:Ping xmlns:m="urn:t">?</m:Ping>""", svc.load(wsdl).single().sampleBody, "without a base directory the import is skipped")
        } finally { Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    @Test fun `rejects documents that are not wsdl 1_1 and never parses doctypes`() {
        assertTrue(assertFailsWith<WsdlException> { svc.load("<a/>") }.message!!.contains("not a WSDL 1.1"))
        assertFailsWith<WsdlException> { svc.load("nope") }
        assertFailsWith<WsdlException> { svc.load("""<!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]><definitions xmlns="http://schemas.xmlsoap.org/wsdl/">&x;</definitions>""") }
        assertTrue(svc.load("""<definitions xmlns="http://schemas.xmlsoap.org/wsdl/"/>""").isEmpty())
        assertNull(svc.load(SHOP_WSDL)[2].documentation)
    }
}
