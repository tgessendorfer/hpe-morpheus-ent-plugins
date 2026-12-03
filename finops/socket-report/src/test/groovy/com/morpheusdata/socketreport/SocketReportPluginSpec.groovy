package com.morpheusdata.socketreport

import spock.lang.Specification

/**
 * Guards the identity of the plugin: the code Morpheus persists, the repo link,
 * the registered providers and the message bundles.
 */
class SocketReportPluginSpec extends Specification {

	// The provider codes from the migration plan, section 4. Exactly one per plugin.
	static final List<String> PROVIDER_CODES = ['socket-usage-report']

	SocketReportPlugin plugin = new SocketReportPlugin()

	def setup() {
		plugin.initialize()
	}

	def "getCode() matches the manifest Morpheus-Code"() {
		expect:
		System.getProperty('morpheus.code')
		plugin.code == System.getProperty('morpheus.code')
		plugin.code == 'morpheus-socket-report-plugin'
	}

	def "website URL matches the manifest Morpheus-Repo and points to finops/socket-report"() {
		expect:
		plugin.websiteUrl == System.getProperty('morpheus.repo')
		plugin.websiteUrl.endsWith('/tree/main/finops/socket-report')
	}

	def "description fits the 255 characters of plugin_instance.description"() {
		expect:
		plugin.description
		plugin.description.length() <= 255
	}

	def "the plugin registers exactly the expected providers"() {
		expect:
		plugin.providers*.code as Set == PROVIDER_CODES as Set
	}

	def "English and German message bundles have the same keys"() {
		given:
		Properties en = bundle('i18n/messages.properties')
		Properties de = bundle('i18n/messages_de.properties')

		expect:
		!en.isEmpty()
		en.stringPropertyNames() == de.stringPropertyNames()
	}

	def "the report template uses its own KPI classes, not Morpheus' stat classes"() {
		given: 'the shipped template'
		String hbs = SocketReportPluginSpec.classLoader
			.getResourceAsStream('renderer/hbs/socketUsageReport.hbs')
			.withCloseable { it.getText('UTF-8') }

		expect: 'own classes, so a Morpheus theme change cannot restyle the header'
		hbs.contains('finops-kpis')
		hbs.contains('finops-kpi-value')

		and: 'none of the Morpheus stat classes'
		!hbs.contains('big-stat')
		!hbs.contains('count-stats')
		!hbs.contains('stats-container')
		!hbs.contains('intro-stats')
	}

	private static Properties bundle(String path) {
		Properties p = new Properties()
		InputStream is = SocketReportPluginSpec.classLoader.getResourceAsStream(path)
		assert is != null : "missing resource ${path}"
		is.withCloseable { p.load(it) }
		return p
	}
}
