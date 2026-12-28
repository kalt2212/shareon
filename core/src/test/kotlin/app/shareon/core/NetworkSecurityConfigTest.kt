package app.shareon.core

import org.junit.Assert.assertThrows
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** CI runs :core:test from the core project. Inspect the same source policy used to build the APK. */
class NetworkSecurityConfigTest {
    private val policy = File("../app/src/main/res/xml/network_security_config.xml").readText()
    private val cloud = File("src/main/kotlin/app/shareon/core/cloud")
    private val httpsHost = Regex("""https://([\w.-]+)""")
    private val hosts = cloud.walkTopDown().filter { it.extension == "kt" }
        .flatMap { httpsHost.findAll(it.readText()) }.map { it.groupValues[1] }.toSet()

    private fun Element.elements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return List(nodes.length) { nodes.item(it) as Element }
    }

    private fun verify(xml: String) {
        val root = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(xml.byteInputStream()).documentElement
        check(root.tagName == "network-security-config")
        check(root.elements("debug-overrides").isEmpty())
        check(root.elements("certificates").none { it.getAttribute("src") == "user" })
        val base = root.elements("base-config").single()
        check(base.getAttribute("cleartextTrafficPermitted") == "true")
        val anchors = base.elements("trust-anchors").single()
        check(anchors.elements("certificates").map { it.getAttribute("src") } == listOf("system"))
        check(hosts.isNotEmpty())
        for (host in hosts) {
            val matches = root.elements("domain").filter { it.textContent.trim().equals(host, ignoreCase = true) }
            check(matches.size == 1) { "Expected a unique network rule for $host" }
            val config = matches.single().parentNode as Element
            check(config.tagName == "domain-config" && config.getAttribute("cleartextTrafficPermitted") == "false") {
                "Missing explicit HTTPS policy for $host"
            }
        }
    }

    @Test fun productionPolicyRestrictsAllFixedCloudAndOAuthHosts() = verify(policy)

    @Test fun unsafePoliciesFailTheSameChecks() {
        val user = """<trust-anchors><certificates src="user"/></trust-anchors>"""
        val mutations = listOf(
            policy.replace("src=\"system\"", "src=\"user\""),
            policy.replace("src=\"system\"", "src=\"@raw/extra\""),
            policy.replace("</domain-config>", "$user</domain-config>"),
            policy.replace("</network-security-config>", "<debug-overrides/></network-security-config>"),
            policy.replace("cleartextTrafficPermitted=\"false\"", "cleartextTrafficPermitted=\"true\""),
            policy.replace(hosts.first(), "missing.invalid"),
        )
        for (bad in mutations) {
            check(bad != policy)
            assertThrows(IllegalStateException::class.java) { verify(bad) }
        }
    }
}
