/*
 * Copyright 2026 Thomas Gessendorfer.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Derived from the Apache 2.0 licensed HPE morpheus-copilot-plugin.
 */
package com.morpheusdata.openai

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.core.providers.LlmProvider
import com.morpheusdata.model.AccountCredential
import com.morpheusdata.model.AccountIntegration
import com.morpheusdata.model.Icon
import com.morpheusdata.model.NetworkProxy
import com.morpheusdata.model.OptionType
import com.morpheusdata.model.llm.LlmChatMessage
import com.morpheusdata.model.llm.LlmChatRequest
import com.morpheusdata.model.llm.LlmChatResponse
import com.morpheusdata.model.llm.LlmIntegration
import com.morpheusdata.model.llm.LlmModel
import com.morpheusdata.model.llm.LlmTokenUsage
import com.morpheusdata.openai.sync.LlmModelsSync
import com.morpheusdata.response.LlmStreamingResponseHandler
import com.morpheusdata.response.ServiceResponse
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.util.logging.Slf4j

import java.math.RoundingMode
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * LlmProvider implementation for any OpenAI-compatible chat completions API:
 * api.openai.com, OpenRouter, LiteLLM, vLLM, Ollama and the like, over HTTP or HTTPS.
 *
 * Morpheus speaks the OpenAI tool-calling convention internally (tool_calls /
 * tool_call_id in LlmChatMessage metadata), which is what these APIs accept, so
 * messages and tools pass through. What the provider adds: a catalog reduced to
 * chat models, footers kept out of replayed history, provider errors shown in the
 * chat, and reasoning kept out of the answer.
 */
@Slf4j
class OpenAiProvider implements LlmProvider {

	Plugin plugin
	MorpheusContext morpheusContext
	OpenAiApiService apiService

	static final String PROVIDER_CODE = 'openai-llm'
	static final String PROVIDER_NAME = 'OpenAI-Compatible API'
	static final String DEFAULT_API_URL = 'https://api.openai.com/v1'
	// Models that take max_completion_tokens instead of max_tokens and reject sampling
	// parameters: OpenAI's reasoning models, with or without a vendor prefix such as
	// openai/ in a router's catalog. GPT-6 reasons by default; OpenAI's model guide
	// (2026-10-29) says to remove temperature and top_p unless reasoning effort is none.
	static final Pattern REASONING_MODEL_ID = ~/(?i)^(?:[\w.-]+\/)?(?:o\d|gpt-[56]|codex)/
	// Reasoning tokens count against the output limit, and Morpheus asks for 1000 output
	// tokens on every chat request: gpt-5-mini spent all of them thinking and answered
	// nothing (verified 2026-09-21). A reasoning model gets at least this much.
	static final int REASONING_MIN_OUTPUT_TOKENS = 8192
	// Catalog entries that are no chat model: api.openai.com lists embeddings, speech,
	// images, moderation and legacy completion models under the same /models.
	static final Pattern NON_CHAT_MODEL_ID = ~/(?i)(?:^|[\/:.-])(?:embedding|embed|batch|whisper|tts|transcribe|dall-e|image|moderation|realtime|audio|sora|babbage|davinci|computer-use|search|rerank|guard)(?:$|[\/:.-])/
	// OpenAI's legacy completion model, with or without a vendor prefix. Not a bare
	// "instruct": open-weight chat models are named *-Instruct (Llama-3.3-70B-Instruct
	// on vLLM, llama3.1:8b-instruct-q4_K_M on Ollama) and must stay listed.
	static final Pattern LEGACY_COMPLETION_MODEL_ID = ~/(?i)^(?:[\w.-]+\/)?gpt-3\.5-turbo-instruct(?:$|[:.-])/
	// The one endpoint whose model list answers any key, so the key is checked on its own there.
	static final Pattern OPENROUTER_HOST = ~/(?i)^https?:\/\/([\w-]+\.)*openrouter\.ai(\/|$)/
	// OpenAI's own API, with its data residency hosts (us., eu., gb., jp. and others, one
	// label in front of api.openai.com), which answer the same API.
	static final Pattern OPENAI_HOST = ~/(?i)^https?:\/\/([\w-]+\.)?api\.openai\.com(:\d+)?(\/|$)/
	// Models api.openai.com lists under /models but serves only through its Responses API
	// (v1/responses). v1/chat/completions, which this plugin calls, refuses them, so an agent
	// on one fails on every question. Taken from OpenAI's model pages as of 2026-10-29, as
	// patterns so that dated snapshots are covered: the pro models (o1-pro, o3-pro, gpt-5-pro
	// up to gpt-5.5-pro), every codex model (codex-mini-latest, gpt-5-codex up to
	// gpt-5.3-codex), the deep research models, the cyber models and their gpt-daybreak-*
	// aliases. computer-use-preview is Responses-only too; it is already dropped for every
	// endpoint as no chat model. Applied to api.openai.com only: a router or proxy in front
	// of these models (OpenRouter, LiteLLM) may serve them over chat completions itself.
	// The GPT-6 models are deliberately not here: they answer over chat completions and only
	// their tool calls need the Responses API, so they stay listed and an operator hides
	// them with a ! entry in the allow list.
	static final List<Pattern> RESPONSES_ONLY_MODEL_IDS = [
		~/(?i)^(?:o\d+|gpt-\d+(?:\.\d+)*)-pro(?:-|$)/,
		~/(?i)(?:^|-)codex(?:-|$)/,
		~/(?i)(?:^|-)deep-research(?:-|$)/,
		~/(?i)^gpt-\d+(?:\.\d+)*-cyber(?:-|$)/,
		~/(?i)^gpt-daybreak-/
	]
	static final String REASONING_EFFORT_DEFAULT = 'default'
	static final List<String> REASONING_EFFORTS = ['low', 'medium', 'high']
	// Parameters the plugin adds on its own, which not every model or API takes:
	// api.openai.com answers reasoning_effort for gpt-4.1 with 400 "Unsupported parameter",
	// and so does LiteLLM without drop_params. A 400 that names one is answered by asking
	// again without it, and that model at that endpoint is not sent it again.
	static final List<String> OPTIONAL_PARAMETERS = ['reasoning_effort', 'stream_options']
	protected static final Set<String> REJECTED_PARAMETERS = ConcurrentHashMap.newKeySet()
	// A rate limit or an overloaded provider is worth waiting for: twice, as long as
	// the API asks or else 10 and then 20 seconds, never more than 30 seconds at a time.
	static final Set<Integer> WAIT_AND_RETRY_STATUSES = [429, 503] as Set
	static final List<Long> RETRY_WAITS_MS = [10000L, 20000L]
	static final long MAX_RETRY_WAIT_MS = 30000L
	static final int MAX_CONNECTION_RETRIES = 2
	// The heading an error answer starts with, per language. Replayed history drops
	// everything from that heading on, so a model never reads the plugin's error text.
	static final Map<String, String> ERROR_LABELS = [en: 'LLM API error', de: 'LLM-API-Fehler', pl: 'Błąd API LLM']
	static final String ERROR_ANSWER_PATTERN = '(?s)(?:^|\\n\\n)\\*\\*(?:LLM API error|LLM-API-Fehler|Błąd API LLM)(?: \\d{3})?:\\*\\* .*$'
	// What to do about a failure, by HTTP status, in the languages of the footer.
	static final Map<Integer, Map<String, String>> ERROR_HINTS = [
		400: [en: 'The API rejected the request. Another model may accept it.',
			  de: 'Die API hat die Anfrage abgelehnt. Ein anderes Modell nimmt sie vielleicht an.',
			  pl: 'API odrzuciło zapytanie. Inny model może je przyjąć.'],
		401: [en: 'The API did not accept the API key of this integration. Check the key.',
			  de: 'Die API hat den API-Key dieser Integration nicht angenommen. Bitte den Key prüfen.',
			  pl: 'API nie zaakceptowało klucza API tej integracji. Sprawdź klucz.'],
		402: [en: 'The account has no credits left, or the key has reached its limit.',
			  de: 'Das Konto hat kein Guthaben mehr, oder der Key hat sein Limit erreicht.',
			  pl: 'Na koncie skończyły się środki albo klucz osiągnął swój limit.'],
		403: [en: 'The API refused the request, for example through moderation, a guardrail or a key without access to the model.',
			  de: 'Die API hat die Anfrage verweigert, etwa durch Moderation, eine Guardrail oder einen Key ohne Zugriff auf das Modell.',
			  pl: 'API odmówiło wykonania zapytania, na przykład z powodu moderacji, guardraila lub klucza bez dostępu do modelu.'],
		404: [en: 'The model is not available at this API endpoint. Pick another model for the agent.',
			  de: 'Das Modell ist an diesem API-Endpunkt nicht verfügbar. Bitte ein anderes Modell für den Agenten wählen.',
			  pl: 'Model nie jest dostępny pod tym adresem API. Wybierz inny model dla agenta.'],
		408: [en: 'The request timed out. Ask again.',
			  de: 'Die Anfrage hat zu lange gedauert. Bitte erneut fragen.',
			  pl: 'Zapytanie przekroczyło limit czasu. Zapytaj ponownie.'],
		429: [en: 'Too many requests in a short time. Wait a minute and ask again.',
			  de: 'Zu viele Anfragen in kurzer Zeit. Eine Minute warten und erneut fragen.',
			  pl: 'Zbyt wiele zapytań w krótkim czasie. Odczekaj minutę i zapytaj ponownie.'],
		502: [en: 'The model\'s provider is not responding right now. Ask again later or pick another model.',
			  de: 'Der Anbieter des Modells antwortet gerade nicht. Später erneut fragen oder ein anderes Modell wählen.',
			  pl: 'Dostawca modelu w tej chwili nie odpowiada. Zapytaj później lub wybierz inny model.']
	]
	// A model that goes away within this many days says so in its name.
	static final long EXPIRY_NOTICE_DAYS = 365L
	// What an answer says when the output token limit cut it off, per language.
	static final Map<String, String> TRUNCATION_NOTES = [
		en: 'Answer cut off at the output token limit.',
		de: 'Antwort am Ausgabe-Token-Limit abgeschnitten.',
		pl: 'Odpowiedź ucięta na limicie tokenów wyjściowych.'
	]
	// One or more italic usage or truncation lines at the very end of an answer.
	static final String USAGE_FOOTER_PATTERN = '(?:\\s*\\*(?:(?:Tokens|Cost|Kosten|Koszt): [^*\\n]*|Answer cut off at the output token limit\\.|Antwort am Ausgabe-Token-Limit abgeschnitten\\.|Odpowiedź ucięta na limicie tokenów wyjściowych\\.)\\*)+\\s*$'
	// Enough to pick the footer's language, not a language detector: answers in each
	// language are full of its words and next to never contain the others'. Letters
	// only one of the languages uses count extra. "i" is English as well as Polish, so
	// "Can I see my VMs?" ties and stays English.
	static final Map<String, Set<String>> LANGUAGE_MARKERS = [
		en: ['the', 'and', 'is', 'are', 'of', 'to', 'with', 'not', 'no', 'for', 'there', 'this', 'that', 'it', 'be', 'on', 'as', 'by', 'has', 'have',
			 'who', 'what', 'which', 'how', 'many', 'you', 'hello', 'please', 'i'] as Set,
		de: ['der', 'die', 'das', 'den', 'dem', 'und', 'ist', 'sind', 'nicht', 'keine', 'mit', 'auf', 'ein', 'eine', 'gibt', 'es', 'auch', 'wird', 'oder', 'bei', 'zu', 'von', 'im', 'sich', 'wie',
			 'wer', 'welche', 'viele', 'bist', 'du', 'ich', 'hallo', 'bitte'] as Set,
		pl: ['jest', 'są', 'się', 'nie', 'oraz', 'dla', 'czy', 'które', 'który', 'która', 'będzie', 'żadnych', 'działa', 'działają', 'wszystkie', 'w', 'i', 'na',
			 'kim', 'co', 'jak', 'ile', 'jesteś', 'cześć', 'proszę'] as Set
	]
	static final Map<String, String> LANGUAGE_LETTERS = [de: '[äß]', pl: '[ąęłńśźż]']
	// One question is many billed requests once the agent calls tools, and only the
	// last of them carries the answer the footer goes on - so cost is kept per question.
	protected static final ConcurrentHashMap<String, Map> QUESTION_COSTS = new ConcurrentHashMap<>()
	static final long QUESTION_COST_TTL_MS = 60L * 60L * 1000L
	// Morpheus 9.1 keeps the chat memory in a token window (32,000 tokens unless
	// morpheus.ai.chat.maxMemoryTokens says otherwise) and evicts the oldest message
	// first. An agent paging through truncated MCP results with get_result_excerpt fills
	// that window within one question, the question itself drops out, and the model then
	// answers as if the message had been empty. Each tool call id the model issues is
	// mapped to the question it worked on, so a request that lost its question gets it back.
	// The map is shared by every integration and user, so its keys carry the integration and
	// a hash of the system messages too (questionScope): a question only ever goes back into
	// a conversation of the same integration and agent prompt.
	protected static final ConcurrentHashMap<String, Map> QUESTION_BY_TOOL_CALL = new ConcurrentHashMap<>()
	static final long QUESTION_BY_TOOL_CALL_TTL_MS = 60L * 60L * 1000L
	static final int QUESTION_BY_TOOL_CALL_MAX = 10000
	// Morpheus hands the plugin no user, so two users of one agent share a scope, and a backend
	// that names its tool calls in a fixed pattern gives two tool loops running at the same
	// time the same id. A different question stored on a key written less than this long ago
	// is a clash: the key is marked ambiguous and restores nothing until this long after the
	// last clash (see clashChecked). One long tool loop measured 137 s.
	static final long QUESTION_CLASH_WINDOW_MS = 10L * 60L * 1000L
	// A marked key keeps short hashes of the questions that clashed on it, never their text.
	static final int QUESTION_CLASH_HASHES_MAX = 8
	static final String RESTORED_QUESTION_NOTE = '(The chat application dropped this question from the conversation ' +
		'memory while the tool calls below were working on it. It is restored here; answer it.)\n\n'
	static final String REPLACEMENT_CHARACTER_NOTE = 'Some earlier turns of this conversation came back from the chat ' +
		'application with characters replaced by U+FFFD. Treat each such character as unknown and never copy it; ' +
		'write every character of your answer correctly, including umlauts and other accented letters.'

	OpenAiProvider(Plugin plugin, MorpheusContext morpheusContext) {
		this.plugin = plugin
		this.morpheusContext = morpheusContext
		this.apiService = new OpenAiApiService()
	}

	@Override
	String getCode() { return PROVIDER_CODE }

	@Override
	String getName() { return PROVIDER_NAME }

	@Override
	MorpheusContext getMorpheus() { return this.morpheusContext }

	@Override
	Plugin getPlugin() { return this.plugin }

	@Override
	Icon getIcon() {
		// Plugin assets are served from a stable URL, so a changed icon needs a new file
		// name, or browsers keep showing the previous one after an upgrade.
		return new Icon(path: 'openai-compatible-mark.svg', darkPath: 'openai-compatible-mark-white.svg')
	}

	@Override
	String getDescription() {
		// Kept under 255 characters, the size of Morpheus' description columns.
		return 'Chat models of any OpenAI-compatible API - api.openai.com, OpenRouter, LiteLLM, vLLM, Ollama - over HTTP ' +
			'or HTTPS, with MCP tool use, streaming, provider errors in the chat and a usage footer.'
	}

	@Override
	Boolean getCreatable() { return true }

	@Override
	Boolean getEnabled() { return true }

	@Override
	Boolean getChatSupported() { return true }

	@Override
	Boolean getStreamingChatSupported() { return true }

	@Override
	Boolean getEmbeddingSupported() { return false }

	@Override
	List<OptionType> getOptionTypes() {
		List<OptionType> optionTypes = []

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.serviceUrl",
			name: 'Service URL',
			fieldName: 'serviceUrl',
			fieldLabel: 'API Endpoint',
			fieldContext: 'domain',
			inputType: OptionType.InputType.TEXT,
			displayOrder: 0,
			required: true,
			defaultValue: DEFAULT_API_URL,
			helpText: 'Base URL of the OpenAI-compatible API, including its version path: https://api.openai.com/v1, https://openrouter.ai/api/v1, http://litellm.example.com:4000/v1. The plugin appends /models and /chat/completions and changes nothing else. HTTPS endpoints need a certificate the appliance trusts.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.credential",
			name: 'Credentials',
			inputType: OptionType.InputType.CREDENTIAL,
			fieldName: 'type',
			fieldLabel: 'Credentials',
			fieldContext: 'credential',
			required: true,
			displayOrder: 1,
			defaultValue: 'local',
			optionSource: 'credentials',
			config: '{"credentialTypes":["api-key"]}'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.servicePassword",
			name: 'API Key',
			inputType: OptionType.InputType.PASSWORD,
			fieldName: 'servicePassword',
			fieldLabel: 'API Key',
			fieldContext: 'domain',
			displayOrder: 2,
			// Optional: a local endpoint may take no key at all.
			required: false,
			localCredential: true
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.useNetworkProxy",
			name: 'Use Network Proxy',
			fieldName: 'useNetworkProxy',
			fieldLabel: 'Route Outbound Calls Through a Proxy',
			fieldContext: 'config',
			inputType: OptionType.InputType.CHECKBOX,
			displayOrder: 3,
			required: false,
			helpText: 'Off means a direct connection. This checkbox exists because the integration form gives no way to clear a chosen proxy: Morpheus 9.0.1 renders the dropdown below with no empty entry, so unticking this is how you go back to connecting directly.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.networkProxy",
			name: 'Network Proxy',
			fieldName: 'networkProxy',
			fieldLabel: 'Network Proxy',
			fieldContext: 'config',
			inputType: OptionType.InputType.SELECT,
			optionSource: 'networkProxies',
			displayOrder: 4,
			required: false,
			// Both of these are the documented way to offer an empty entry, and
			// Morpheus 9.0.1 honours neither in the integration form. Kept because they
			// are correct, and a release that honours them makes the checkbox redundant.
			noBlank: false,
			noSelection: 'No Proxy',
			helpText: 'The proxy to use, from Infrastructure > Networks > Proxies. Only applied when the box above is ticked. The appliance makes the call, so this is the proxy that needs to reach the API endpoint - each integration picks its own, independently of the proxy any cloud uses.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.maxOutputTokens",
			name: 'Max Output Tokens',
			fieldName: 'maxOutputTokens',
			fieldLabel: 'Default Max Output Tokens',
			fieldContext: 'config',
			inputType: OptionType.InputType.NUMBER,
			displayOrder: 5,
			required: false,
			helpText: 'Sent as max_tokens - max_completion_tokens for OpenAI reasoning models - when the caller asks for less or for no limit; Morpheus asks for 1000 on every chat request. A larger request from the caller is kept. Leave empty to send what the caller asks for, or nothing so each model uses its own maximum; an OpenAI reasoning model then gets at least 8192. Reasoning tokens count against this limit, so a low value can cut off the answers of reasoning models. An answer the limit cuts off says so.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.reasoningEffort",
			name: 'Reasoning Effort',
			fieldName: 'reasoningEffort',
			fieldLabel: 'Reasoning Effort',
			fieldContext: 'config',
			inputType: OptionType.InputType.SELECT,
			optionSource: 'openAiReasoningEfforts',
			displayOrder: 6,
			required: false,
			defaultValue: REASONING_EFFORT_DEFAULT,
			helpText: 'Model default sends nothing and leaves reasoning to each model. Low, Medium or High is sent as reasoning_effort on every request; a model whose API rejects the parameter is asked again without it, and is not sent it again. More effort is slower and uses more output tokens. Reasoning is never shown in the chat.'
		)



		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.modelAllowList",
			name: 'Model Allow List',
			fieldName: 'modelAllowList',
			fieldLabel: 'Only List These Models',
			fieldContext: 'config',
			inputType: OptionType.InputType.TEXT,
			displayOrder: 7,
			required: false,
			// Not empty by default: Morpheus 9.0.1 does not save a text field that is emptied on
			// edit, so an allow list, once set, could never be removed again.
			defaultValue: '*',
			helpText: 'Comma-separated model ids, * as wildcard, e.g. gpt-5*, gpt-4.1-mini. * alone lists every chat model the endpoint serves; use it instead of an empty field, which Morpheus 9.0.1 does not save. An entry starting with ! removes the models it matches, e.g. *, !*-pro*, !*codex*. Models that api.openai.com serves only through its Responses API are never listed. A model that drops out is removed on save unless an agent uses it.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.usageFooter",
			name: 'Usage Footer',
			fieldName: 'usageFooter',
			fieldLabel: 'Append Usage to Answers',
			fieldContext: 'config',
			inputType: OptionType.InputType.CHECKBOX,
			displayOrder: 8,
			required: false,
			helpText: 'Adds an italic line to the end of each final answer with the tokens of the last request - or, when the API reports a cost per request as OpenRouter does, what the whole question cost over all of its requests. Morpheus shows no usage anywhere in the chat. Tool-call turns are left untouched, and the line is removed before an answer is replayed as history.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.chatErrors",
			name: 'Errors in Chat',
			fieldName: 'chatErrors',
			fieldLabel: 'Show API Errors in Chat',
			fieldContext: 'config',
			inputType: OptionType.InputType.CHECKBOX,
			displayOrder: 9,
			required: false,
			defaultValue: 'on',
			helpText: 'On by default. When the API refuses a question - a wrong key, no credits left, a rate limit, a model that is down - the chat shows the API\'s message and what to do about it, instead of Morpheus\' generic error. The message is left out when the conversation is replayed to the model. A rate limit or an overloaded provider is waited out twice before that.'
		)

		optionTypes << new OptionType(
			code: "${PROVIDER_CODE}.dropEmptyToolArguments",
			name: 'Drop Empty Tool Arguments',
			fieldName: 'dropEmptyToolArguments',
			fieldLabel: 'Drop Empty Tool Arguments',
			fieldContext: 'config',
			inputType: OptionType.InputType.CHECKBOX,
			displayOrder: 10,
			required: false,
			defaultValue: 'on',
			helpText: 'On by default. Some models fill every optional parameter of a tool call with an empty string, 0 or false, and the built-in Morpheus tools treat those as filters: list_servers then finds no servers. With this on, such top-level arguments are removed before Morpheus runs the tool, which is the same as leaving them out. Arguments the tool marks as required are kept, and so is false where the tool defaults to true. Untick it to forward tool calls exactly as the model wrote them.'
		)

		// Labels and help texts resolve through the plugin's i18n bundles in
		// src/main/resources/i18n, in the viewer's language; the literal texts above
		// stay as the fallback.
		optionTypes.each { OptionType optionType ->
			optionType.fieldCode = "${optionType.code}.label".toString()
			if (optionType.helpText) {
				optionType.helpTextI18nCode = "${optionType.code}.help".toString()
			}
		}
		return optionTypes
	}

	@Override
	ServiceResponse validate(LlmIntegration llmIntegration, Map opts) {
		try {
			AccountIntegration accountIntegration = llmIntegration?.accountIntegration
			if (!accountIntegration) {
				return validationError('Account integration is required for the OpenAI-compatible integration')
			}
			String baseUrl = resolveBaseUrl(accountIntegration)
			if (!(baseUrl ==~ /(?i)https?:\/\/\S+/)) {
				return validationError("The API Endpoint must be an http:// or https:// URL, not '${accountIntegration.serviceUrl}'")
			}
			// The key is optional: a LiteLLM, vLLM or Ollama endpoint on the LAN may take none.
			// Sent when set, so a wrong key fails here rather than in the first chat.
			String apiKey = resolveApiKey(accountIntegration)
			Map clientOpts = buildClientOpts(accountIntegration)
			Map modelsResult = apiService.listModels(baseUrl, apiKey, clientOpts) ?: [success: false, msg: 'no response']
			if (!modelsResult.success) {
				return validationError(explainValidationFailure(baseUrl, modelsResult))
			}
			// A base URL one level short of the API answers /models with a web page and 200.
			if (!(modelsResult.data instanceof Map && (modelsResult.data as Map).data instanceof List)) {
				return validationError("${baseUrl}${OpenAiApiService.MODELS_PATH} returned no model list. " +
					"Check the API Endpoint: most OpenAI-compatible APIs sit under /v1, for example ${DEFAULT_API_URL}.")
			}
			// OpenRouter serves its model list to anyone, so a wrong key passed here (verified
			// 2026-09-21, 287 models synced with a LiteLLM key). Its /key record is free and
			// answers 401 to a key it does not know.
			if (isOpenRouter(baseUrl)) {
				Map keyResult = apiService.getKey(baseUrl, apiKey, clientOpts) ?: [success: false, msg: 'no response']
				if (!keyResult.success) {
					return validationError("OpenRouter did not accept the API key at ${baseUrl}${OpenAiApiService.KEY_PATH}: ${keyResult.msg}. Check the API key.")
				}
			}
			return ServiceResponse.success(llmIntegration)
		} catch (Exception e) {
			log.error("Error verifying OpenAI-compatible integration: ${e.message}", e)
			return errorResponse("Verification failed: ${e.message}")
		}
	}

	/** openrouter.ai and its regional subdomains. */
	protected static boolean isOpenRouter(String baseUrl) {
		return baseUrl && OPENROUTER_HOST.matcher(baseUrl).find()
	}

	/** api.openai.com and its regional hosts such as eu.api.openai.com. */
	protected static boolean isOpenAi(String baseUrl) {
		return baseUrl && OPENAI_HOST.matcher(baseUrl).find()
	}

	/** The failed model list call, naming the URL, with a hint for the statuses that have an obvious cause. */
	protected static String explainValidationFailure(String baseUrl, Map modelsResult) {
		String message = "Could not load the model list from ${baseUrl}${OpenAiApiService.MODELS_PATH}: ${modelsResult.msg}"
		Integer status = failureStatus(modelsResult)
		if (status == 401 || status == 403) {
			return "${message}. Check the API key."
		}
		if (status == 404) {
			return "${message}. Check the API Endpoint: most OpenAI-compatible APIs sit under /v1, for example ${DEFAULT_API_URL}."
		}
		if (modelsResult.msg?.toString()?.contains('handshake_failure')) {
			return "${message}. The TLS handshake failed; the appliance may not trust the endpoint's certificate."
		}
		return message
	}

	/** Logged as well as returned, so the reason is in the appliance log whatever the form shows. */
	protected ServiceResponse validationError(String message) {
		log.warn("OpenAI-compatible integration validation failed: ${message}")
		return errorResponse(message)
	}

	/** ServiceResponse.error(String) leaves msg empty, so the message is set there as well. */
	protected static ServiceResponse errorResponse(String message) {
		ServiceResponse response = ServiceResponse.error(message)
		response.msg = message
		return response
	}

	@Override
	void refresh(LlmIntegration llmIntegration) {
		AccountIntegration accountIntegration = llmIntegration?.accountIntegration
		if (!accountIntegration) {
			log.warn('Cannot refresh OpenAI-compatible integration - account integration is missing')
			return
		}
		try {
			String apiKey = resolveApiKey(accountIntegration)
			// Refresh runs on a schedule, long after anyone was watching the form. It
			// needs the proxy as much as the chat does, or the catalog quietly goes stale.
			new LlmModelsSync(morpheusContext, llmIntegration, PROVIDER_CODE, apiService)
				.execute(resolveBaseUrl(accountIntegration), apiKey, buildClientOpts(accountIntegration)) { Map apiResponse ->
					buildModelsFromApiResponse(llmIntegration, apiResponse)
				}
		} catch (Exception e) {
			log.error("Error refreshing OpenAI-compatible integration: ${e.message}", e)
		}
	}

	@Override
	ServiceResponse<LlmChatResponse> generateResponse(LlmIntegration llmIntegration, LlmChatRequest request, Map opts) {
		AccountIntegration accountIntegration = llmIntegration?.accountIntegration
		if (!accountIntegration) {
			return errorResponse('Account integration is required for the OpenAI-compatible integration')
		}
		String apiKey = resolveApiKey(accountIntegration)
		String baseUrl = resolveBaseUrl(accountIntegration)
		Map requestBody = buildChatRequestBody(request, accountIntegration, false)
		Map requestOpts = buildChatClientOpts(accountIntegration, opts)

		Closure<Map> call = { apiService.createChatCompletion(baseUrl, apiKey, requestBody, requestOpts) }
		Map result = callWithRetries(call)
		while (dropRejectedParameter(baseUrl, requestBody, result)) {
			result = callWithRetries(call)
		}

		if (result?.success && result.data instanceof Map) {
			Map data = result.data as Map
			if (data.error instanceof Map) {
				Map error = data.error as Map
				String message = explainError(OpenAiApiService.describeError(error))
				return chatFailure(accountIntegration, request, requestBody, OpenAiApiService.statusCodeOf(error.code),
					"Chat completion failed: ${message}".toString())
			}
			LlmChatResponse response = trackQuestionCost(requestBody, parseChatResponse(data), accountIntegration.id)
			rememberQuestion(requestBody, response, accountIntegration.id)
			dropEmptyToolArguments(response, accountIntegration, requestBody.tools as List)
			return ServiceResponse.success(appendUsageFooter(response, accountIntegration))
		}
		return chatFailure(accountIntegration, request, requestBody, failureStatus(result),
			explainError(result?.msg?.toString()) ?: 'Chat completion failed')
	}

	/**
	 * A chat request that failed for good. Morpheus replaces any provider error with a
	 * generic text - "The AI model is no longer available", "An error occurred while
	 * processing your request" - so unless the integration says otherwise, the failure
	 * goes back as an answer that shows the API's message.
	 */
	protected ServiceResponse<LlmChatResponse> chatFailure(AccountIntegration accountIntegration, LlmChatRequest request, Map requestBody,
														   Integer status, String message) {
		log.warn("OpenAI-compatible chat completion failed: ${message}")
		if (!isChatErrorsEnabled(accountIntegration)) {
			return errorResponse(message)
		}
		return ServiceResponse.success(buildErrorAnswer(accountIntegration, request, requestBody, status, message, null))
	}

	/**
	 * When the API refused the request with a 400 that names a parameter the plugin added
	 * on its own, removes that parameter and remembers that this model at this endpoint
	 * does not take it. True when the request is worth sending again.
	 */
	protected boolean dropRejectedParameter(String baseUrl, Map requestBody, Map result) {
		if (result == null || result.success || failureStatus(result) != 400) {
			return false
		}
		String message = result.msg?.toString() ?: ''
		String parameter = OPTIONAL_PARAMETERS.find { String name -> requestBody?.containsKey(name) && message.contains(name) }
		if (!parameter) {
			return false
		}
		requestBody.remove(parameter)
		if (REJECTED_PARAMETERS.add(rejectedParameterKey(baseUrl, requestBody.model, parameter))) {
			log.warn("The API at ${baseUrl} rejected ${parameter} for model ${requestBody.model}; asking again without it, " +
				"and not sending it to this model again: ${message}")
		}
		return true
	}

	protected static String rejectedParameterKey(String baseUrl, def model, String parameter) {
		return "${baseUrl}|${model ?: ''}|${parameter}".toString()
	}

	/**
	 * Runs a call until it succeeds or is not worth repeating. A connection failure is
	 * tried twice more; a rate limit or an overloaded provider twice more after a wait.
	 * {@code mayRetry} lets a stream stop retrying once text has reached the chat.
	 */
	protected Map callWithRetries(Closure<Map> call, Closure<Boolean> mayRetry = { true }) {
		Map result = null
		int connectionRetries = 0
		int waitRetries = 0
		while (true) {
			try {
				result = call.call()
			} catch (Exception e) {
				result = [success: false, msg: e.message]
			}
			if (result?.success || !mayRetry.call()) {
				return result
			}
			if (isRetryableError(result?.msg?.toString()) && connectionRetries < MAX_CONNECTION_RETRIES) {
				connectionRetries++
				log.warn("OpenAI-compatible API retry ${connectionRetries}/${MAX_CONNECTION_RETRIES} after connection failure: ${result?.msg}")
				sleeper.call(1500L * connectionRetries)
				continue
			}
			Long wait = retryWaitMillis(result, waitRetries)
			if (wait == null) {
				return result
			}
			waitRetries++
			log.warn("The API answered ${failureStatus(result)}, asking again in ${wait.intdiv(1000)} s (${waitRetries}/${RETRY_WAITS_MS.size()}): ${result?.msg}")
			sleeper.call(wait)
		}
	}

	/** Waits between retries; tests replace it. */
	protected Closure sleeper = { long millis -> Thread.sleep(millis) }

	/** How long to wait before asking again, or null when the failure is not worth another try. */
	protected static Long retryWaitMillis(Map result, int retriesSoFar) {
		if (retriesSoFar >= RETRY_WAITS_MS.size() || !(failureStatus(result) in WAIT_AND_RETRY_STATUSES)) {
			return null
		}
		Integer retryAfter = toInteger(result?.retryAfter)
		long wait = retryAfter != null ? retryAfter * 1000L : RETRY_WAITS_MS[retriesSoFar]
		return Math.min(Math.max(wait, 0L), MAX_RETRY_WAIT_MS)
	}

	/** The HTTP status of a failed call: as the api service reports it, else from the message. */
	protected static Integer failureStatus(Map result) {
		if (result?.statusCode instanceof Number) {
			return ((Number) result.statusCode).intValue()
		}
		def matcher = (result?.msg?.toString() ?: '') =~ /returned (\d{3})\b/
		return matcher.find() ? Integer.valueOf(matcher.group(1)) : null
	}

	/**
	 * The answer that stands in for a failed request: the API's message under a heading
	 * with the status, what to do about it, and - with the footer on - what the question
	 * cost until then. In the language of the question, the only text there is to go by.
	 */
	protected LlmChatResponse buildErrorAnswer(AccountIntegration accountIntegration, LlmChatRequest request, Map requestBody,
											   Integer status, String message, String streamedText) {
		String language = answerLanguage(lastUserMessage(request))
		StringBuilder content = new StringBuilder()
		if (streamedText?.trim()) {
			content.append(streamedText.trim()).append('\n\n')
		}
		content.append("**${ERROR_LABELS[language]}${status ? ' ' + status : ''}:** ${displayMessage(message)}")
		String hint = errorHint(status, message, language)
		if (hint) {
			content.append('\n\n').append(hint)
		}

		LlmChatMessage chatMessage = new LlmChatMessage()
		chatMessage.role = 'assistant'
		chatMessage.content = content.toString()
		LlmChatResponse response = new LlmChatResponse()
		response.message = chatMessage
		response.finishReason = 'stop'
		response.metadata = [error: true, error_status: status, answer_language: language]

		// The failed request ends the question, so its cost tally closes here.
		Map tally = requestBody != null ? QUESTION_COSTS.remove(questionKey(requestBody, accountIntegration?.id)) : null
		if (tally) {
			response.metadata.put('question_cost', tally.total)
			response.metadata.put('question_requests', tally.requests)
		}
		return appendUsageFooter(response, accountIntegration)
	}

	protected static String lastUserMessage(LlmChatRequest request) {
		LlmChatMessage last = request?.messages?.reverse()?.find { LlmChatMessage msg -> msg?.role?.toLowerCase() == 'user' }
		return last?.content?.toString() ?: ''
	}

	/** The API's message without the prefixes the heading already says. */
	protected static String displayMessage(String message) {
		String stripped = (message ?: '').replaceFirst(/^(?:(?:Chat completion failed|Stream error): )?(?:API returned \d{3}:? ?)?/, '').trim()
		return stripped ?: message
	}

	/** Null without a status. */
	protected static String errorHint(Integer status, String message, String language) {
		if (status == null) {
			return null
		}
		Map<String, String> hints = ERROR_HINTS[status] ?: (status >= 500 ? ERROR_HINTS[502] : null)
		return hints ? (hints[language] ?: hints.en) : null
	}

	/** Room for hints an API's own message leaves out; none needed yet. */
	protected static String explainError(String message) {
		return message
	}

	@Override
	void streamResponse(LlmIntegration llmIntegration, LlmChatRequest request, LlmStreamingResponseHandler handler, Map opts) {
		AccountIntegration accountIntegration = llmIntegration?.accountIntegration
		Map requestBody = null
		StringBuilder streamed = new StringBuilder()
		try {
			if (!accountIntegration) {
				handler?.onError(new IllegalArgumentException('Account integration is required for the OpenAI-compatible integration'))
				return
			}
			String apiKey = resolveApiKey(accountIntegration)
			String baseUrl = resolveBaseUrl(accountIntegration)
			requestBody = buildChatRequestBody(request, accountIntegration, true)
			Map clientOpts = buildChatClientOpts(accountIntegration, opts)

			// Once text has reached the chat, another try would repeat it.
			Closure<Map> call = {
				apiService.streamChatCompletion(baseUrl, apiKey, requestBody, { String chunk ->
					streamed.append(chunk)
					handler?.onPartialResponse(chunk)
				}, clientOpts)
			}
			Closure<Boolean> nothingStreamed = { streamed.length() == 0 }
			Map result = callWithRetries(call, nothingStreamed)
			while (nothingStreamed.call() && dropRejectedParameter(baseUrl, requestBody, result)) {
				result = callWithRetries(call, nothingStreamed)
			}

			if (result?.success && result.data instanceof Map) {
				LlmChatResponse response = trackQuestionCost(requestBody, parseChatResponse(result.data as Map), accountIntegration.id)
				rememberQuestion(requestBody, response, accountIntegration.id)
				dropEmptyToolArguments(response, accountIntegration, requestBody.tools as List)
				handler?.onCompleteResponse(appendUsageFooter(response, accountIntegration))
				return
			}
			String message = explainError(result?.msg?.toString()) ?: 'Streaming chat completion failed'
			log.warn("OpenAI-compatible streaming chat failed: ${message}")
			streamFailure(accountIntegration, request, requestBody, handler, failureStatus(result), message, streamed.toString(), null)
		} catch (Exception e) {
			log.error("Error during OpenAI-compatible streaming chat: ${e.message}", e)
			streamFailure(accountIntegration, request, requestBody, handler, null, e.message ?: e.class.simpleName, streamed.toString(), e)
		}
	}

	/** Like chatFailure, for a stream: an answer after the text that already arrived, or the error. */
	protected void streamFailure(AccountIntegration accountIntegration, LlmChatRequest request, Map requestBody, LlmStreamingResponseHandler handler,
								 Integer status, String message, String streamedText, Exception cause) {
		if (accountIntegration == null || !isChatErrorsEnabled(accountIntegration)) {
			handler?.onError(cause ?: new RuntimeException(message))
			return
		}
		handler?.onCompleteResponse(buildErrorAnswer(accountIntegration, request, requestBody, status, message, streamedText))
	}

	// ------------------------------------------------------------------
	// Request: Morpheus -> /chat/completions
	// ------------------------------------------------------------------

	/**
	 * Build a /chat/completions request body from an LlmChatRequest.
	 *
	 * Both sides speak the OpenAI format, so this is mostly a copy. Sampling
	 * parameters are forwarded unchanged, except to OpenAI's reasoning models:
	 * Morpheus sends a temperature on every request, and api.openai.com answers a
	 * temperature for o-series, GPT-5 or GPT-6 models with 400. Those models also take
	 * max_completion_tokens instead of the deprecated max_tokens.
	 */
	protected Map buildChatRequestBody(LlmChatRequest request, AccountIntegration accountIntegration, Boolean stream) {
		List<Map> messages = []
		request.messages?.each { LlmChatMessage msg ->
			String role = msg.role?.toLowerCase() ?: 'user'
			Map metadata = msg.metadata ?: [:]
			String content = msg.content?.toString() ?: ''

			if (role == 'tool' || metadata.tool_call_id) {
				messages << [role: 'tool', tool_call_id: metadata.tool_call_id?.toString(), content: content]
				return
			}
			if (role == 'assistant') {
				// A final answer comes back as history on the next question. Left in, its
				// usage footer teaches the model to write one itself, with invented numbers,
				// and an error answer is the plugin speaking, not the model.
				String replayed = stripErrorAnswer(stripUsageFooter(content))
				List<Map> toolCalls = normalizeToolCalls(metadata.tool_calls)
				if (content.trim() && !replayed.trim() && !toolCalls) {
					return
				}
				Map assistant = [role: 'assistant', content: replayed]
				if (toolCalls) {
					assistant.tool_calls = toolCalls
				}
				messages << assistant
				return
			}
			messages << [role: role in ['system', 'developer'] ? 'system' : 'user', content: content]
		}

		Map requestBody = [:]
		if (request.model) {
			requestBody.model = request.model
		}
		requestBody.messages = messages

		boolean reasoningModel = isReasoningModel(request.model)
		Integer configuredMaxTokens = resolveDefaultMaxOutputTokens(accountIntegration)
		Integer maxTokens = resolveMaxTokens(request.maxOutputTokens, configuredMaxTokens)
		if (reasoningModel && configuredMaxTokens == null && maxTokens != null && maxTokens < REASONING_MIN_OUTPUT_TOKENS) {
			// The integration's own default is an operator's choice and stays; without one, the
			// caller's limit is Morpheus' generic 1000, which starves a reasoning model.
			maxTokens = REASONING_MIN_OUTPUT_TOKENS
		}
		if (maxTokens) {
			requestBody.put(reasoningModel ? 'max_completion_tokens' : 'max_tokens', maxTokens)
		}
		if (request.temperature != null && !reasoningModel) {
			requestBody.temperature = request.temperature
		}
		if (request.topP != null && !reasoningModel) {
			requestBody.top_p = request.topP
		}
		if (request.stopSequences) {
			requestBody.stop = request.stopSequences
		}

		// The tools go on every request of a tool loop, not only the first.
		List<Map> tools = normalizeTools(request.options?.tools)
		if (tools) {
			requestBody.tools = tools
			if (request.options?.tool_choice != null) {
				requestBody.tool_choice = request.options.tool_choice
			}
		}

		String baseUrl = resolveBaseUrl(accountIntegration)
		String effort = resolveReasoningEffort(accountIntegration)
		if (effort && !isRejectedParameter(baseUrl, request.model, 'reasoning_effort')) {
			// OpenAI's parameter; OpenRouter and LiteLLM accept it as well.
			requestBody.reasoning_effort = effort
		}
		if (stream != null) {
			requestBody.stream = stream
		}
		if (stream && !isRejectedParameter(baseUrl, request.model, 'stream_options')) {
			// api.openai.com and vLLM report the usage of a stream only when asked; without it
			// a streamed answer gets no footer and the log no usage line.
			requestBody.stream_options = [include_usage: true]
		}
		// The shape of the request, never its content: enough to see from the log what a
		// model was asked for when its answer comes back empty or cut off.
		if (restoreLostQuestion(messages, accountIntegration?.id)) {
			log.info("Restored the user's question, which the Morpheus chat memory had dropped during a tool loop (${messages.size()} messages)")
		}
		log.info("Request: model=${requestBody.model} messages=${messages.size()} tools=${tools ? tools.size() : 0} " +
			"${requestBody.containsKey('max_completion_tokens') ? 'max_completion_tokens=' + requestBody.max_completion_tokens : 'max_tokens=' + requestBody.max_tokens} " +
			"temperature=${requestBody.temperature} reasoning_effort=${requestBody.reasoning_effort} stream=${requestBody.stream}")

		int replaced = countReplacementChars(messages)
		if (replaced) {
			log.warn("Replayed conversation contains ${replaced} U+FFFD replacement characters (${describeReplacementContext(messages)})")
			// Left behind by requests whose bodies went out in the wrong encoding: the API turned
			// each non-ASCII byte into U+FFFD, the model repeated it, and Morpheus stored the
			// answer that way. A model reading "L�uft" in its own answer keeps writing it.
			insertSystemNote(messages, REPLACEMENT_CHARACTER_NOTE)
		}
		return requestBody
	}

	/** Name and arguments of a tool call, the arguments cut to a log-friendly length. */
	protected static String describeToolCall(Map call) {
		Map function = call.function as Map
		String arguments = function.arguments?.toString() ?: '{}'
		return "${function.name} ${arguments.length() > 300 ? arguments.substring(0, 300) + '...' : arguments}".toString()
	}

	/** OpenAI's o-series, GPT-5, GPT-6 and codex models, with or without a vendor prefix. */
	protected static boolean isReasoningModel(String modelId) {
		return modelId && REASONING_MODEL_ID.matcher(modelId.trim()).find()
	}

	/**
	 * Tool definitions in OpenAI shape. Morpheus already sends that shape; a bare
	 * {name, description, parameters} definition is wrapped rather than dropped.
	 */
	protected static List<Map> normalizeTools(def tools) {
		if (!(tools instanceof List)) {
			return []
		}
		List<Map> normalized = []
		(tools as List).each { tool ->
			if (!(tool instanceof Map)) {
				return
			}
			Map toolMap = tool as Map
			if (toolMap.function instanceof Map) {
				normalized << toolMap
				return
			}
			if (!toolMap.name) {
				return
			}
			Map function = [name: toolMap.name.toString()]
			if (toolMap.description) {
				function.description = toolMap.description.toString()
			}
			function.parameters = toolMap.parameters instanceof Map ? toolMap.parameters : [type: 'object', properties: [:]]
			normalized << [type: 'function', function: function]
		}
		return normalized
	}

	/**
	 * Tool calls in OpenAI shape with the arguments as a JSON string - for the
	 * calls Morpheus replays as well as the ones a model returns.
	 */
	protected static List<Map> normalizeToolCalls(def toolCalls) {
		if (!(toolCalls instanceof List)) {
			return []
		}
		List<Map> normalized = []
		(toolCalls as List).each { entry ->
			if (!(entry instanceof Map)) {
				return
			}
			Map call = entry as Map
			Map function = call.function instanceof Map ? call.function as Map : [:]
			String name = function.name?.toString()
			if (!name) {
				return
			}
			def arguments = function.arguments
			String json = (arguments instanceof Map || arguments instanceof List) ? JsonOutput.toJson(arguments) : arguments?.toString()?.trim()
			normalized << [
				id      : call.id?.toString() ?: "call_${UUID.randomUUID().toString().replace('-', '')}".toString(),
				type    : 'function',
				function: [name: name, arguments: json ?: '{}']
			]
		}
		return normalized
	}

	/** Adds a system message after the leading system messages, so their prefix stays unchanged. */
	protected static void insertSystemNote(List<Map> messages, String note) {
		int position = 0
		while (position < messages.size() && messages[position].role == 'system') {
			position++
		}
		messages.add(position, [role: 'system', content: note])
	}

	// ------------------------------------------------------------------
	// Response: /chat/completions -> Morpheus
	// ------------------------------------------------------------------

	/**
	 * Turn a /chat/completions response (or an accumulated stream) into an
	 * LlmChatResponse.
	 */
	protected LlmChatResponse parseChatResponse(Map data) {
		LlmChatResponse response = new LlmChatResponse()
		if (response.metadata == null) {
			response.metadata = [:]
		}
		response.id = data.id?.toString()
		response.model = data.model?.toString()

		List choices = data.choices instanceof List ? data.choices as List : []
		Map choice = choices && choices[0] instanceof Map ? choices[0] as Map : [:]
		Map message = choice.message instanceof Map ? choice.message as Map : [:]
		response.finishReason = choice.finish_reason?.toString()

		LlmChatMessage chatMessage = new LlmChatMessage()
		chatMessage.role = 'assistant'
		// A tool-call turn comes back with content null.
		String content = message.content?.toString() ?: ''
		if (!content && message.refusal) {
			content = message.refusal.toString()
		}
		chatMessage.content = content
		response.message = chatMessage

		def rawToolCalls = message.tool_calls
		if (response.finishReason == 'length' && rawToolCalls instanceof List) {
			// The token limit can cut a tool call off in the middle of its arguments. Run, the
			// half-written JSON fails or does something else than the model meant; dropped, the
			// complete calls still run, and with none left the answer says it was cut off.
			List complete = (rawToolCalls as List).findAll { def entry -> hasCompleteArguments(entry) }
			if (complete.size() < (rawToolCalls as List).size()) {
				log.warn("Dropped ${(rawToolCalls as List).size() - complete.size()} tool call(s) the output token limit cut off")
			}
			rawToolCalls = complete
		}
		List<Map> toolCalls = normalizeToolCalls(rawToolCalls)
		if (toolCalls) {
			// Morpheus runs the tools only when the turn ends in tool_calls.
			response.finishReason = 'tool_calls'
			// The chat shows no trace of tool use, so without this an answer built from
			// MCP data cannot be told apart from one the model made up.
			// With the arguments: Morpheus' built-in tools treat "" and 0 as filters, and some
			// models fill every optional parameter that way - "0 servers" then has a reason.
			log.info("Tool calls: ${toolCalls.collect { Map call -> describeToolCall(call) }.join('; ')}")
			response.metadata.put('tool_calls', toolCalls)
			chatMessage.metadata = [tool_calls: toolCalls]
		}

		// Reasoning stays out of the content: Morpheus shows the content as the answer
		// and replays it as history on every later request. OpenRouter names the field
		// reasoning, DeepSeek-style APIs and LiteLLM reasoning_content.
		String reasoning = [message.reasoning, message.reasoning_content].find { it instanceof CharSequence && it.toString() }?.toString()
		if (reasoning) {
			response.metadata.put('reasoning', reasoning)
		}
		// An answer the token limit cut off ends mid-sentence, and the chat gives no sign of
		// it. The note is in the answer's language, and stripped again with the footer.
		if (response.finishReason == 'length' && !toolCalls) {
			// With no text at all - a reasoning model that thought its whole budget away -
			// the note is the answer, or Morpheus shows its generic "empty response" text.
			String language = answerLanguage(content)
			chatMessage.content = (content.trim() ? content.trim() + '\n\n' : '') + "*${TRUNCATION_NOTES[language]}*".toString()
			response.metadata.put('truncated', true)
		}
		if (data.provider) {
			response.metadata.put('provider', data.provider.toString())
		}

		if (data.usage instanceof Map) {
			Map usage = data.usage as Map
			Map promptDetails = usage.prompt_tokens_details instanceof Map ? usage.prompt_tokens_details as Map : [:]
			Map completionDetails = usage.completion_tokens_details instanceof Map ? usage.completion_tokens_details as Map : [:]
			Integer inputTokens = toInteger(usage.prompt_tokens)
			Integer outputTokens = toInteger(usage.completion_tokens)
			Integer totalTokens = toInteger(usage.total_tokens)
			Integer cachedTokens = toInteger(promptDetails.cached_tokens)
			Integer reasoningTokens = toInteger(completionDetails.reasoning_tokens)

			LlmTokenUsage tokenUsage = new LlmTokenUsage()
			tokenUsage.inputTokens = inputTokens
			tokenUsage.outputTokens = outputTokens
			if (totalTokens != null) {
				tokenUsage.totalTokens = totalTokens
			} else if (inputTokens != null || outputTokens != null) {
				tokenUsage.totalTokens = (inputTokens ?: 0) + (outputTokens ?: 0)
			}
			response.tokenUsage = tokenUsage
			if (cachedTokens != null) {
				response.metadata.put('cached_tokens', cachedTokens)
			}
			if (reasoningTokens != null) {
				response.metadata.put('reasoning_tokens', reasoningTokens)
			}
			BigDecimal cost = usage.cost instanceof Number ? new BigDecimal(usage.cost.toString()) : null
			if (cost != null) {
				response.metadata.put('cost', cost)
			}
			// Morpheus shows no usage anywhere. This line is how to see which upstream
			// provider served a request, whether caching worked, and what it cost.
			log.info("Usage: model=${response.model} provider=${data.provider ?: 'unknown'} " +
				"input=${inputTokens ?: 0} cached=${cachedTokens ?: 0} output=${outputTokens ?: 0} " +
				"reasoning=${reasoningTokens ?: 0} cost=${cost != null ? cost.toPlainString() : 'n/a'}")
		}
		return response
	}

	/** A tool call whose arguments are an object, or a JSON string that parses as one. */
	protected static boolean hasCompleteArguments(def entry) {
		def arguments = entry instanceof Map && (entry as Map).function instanceof Map ? ((entry as Map).function as Map).arguments : null
		if (arguments instanceof Map) {
			return true
		}
		if (!(arguments instanceof CharSequence) || !arguments.toString().trim()) {
			return false
		}
		try {
			return new JsonSlurper().parseText(arguments.toString()) instanceof Map
		} catch (Exception ignored) {
			return false
		}
	}

	/**
	 * Removes the arguments a model only filled in for the sake of it. gpt-5.4-mini
	 * sends list_servers every optional parameter as "", 0 or false; Morpheus' built-in
	 * tools take each of those as a filter and answer with nothing (verified 2026-09-21
	 * on 9.0.2). A dropped argument is the same as one the model never wrote. What the
	 * tool's definition in the request says still counts: a required argument stays, since
	 * leaving it out fails the call (get_result_excerpt from offset 0), and so does false
	 * where the definition defaults to true, since leaving it out would turn it into true.
	 */
	protected void dropEmptyToolArguments(LlmChatResponse response, AccountIntegration accountIntegration, List tools = null) {
		if (!isDropEmptyToolArgumentsEnabled(accountIntegration)) {
			return
		}
		List<Map> toolCalls = response?.metadata?.get('tool_calls') instanceof List ? response.metadata.get('tool_calls') as List<Map> : null
		if (!toolCalls) {
			return
		}
		Map<String, Map> schemas = toolSchemas(tools)
		toolCalls.each { Map call ->
			Map function = call.function as Map
			Map<String, List<String>> result = pruneEmptyArguments(function.arguments?.toString(), schemas[function.name?.toString()])
			if (result.dropped) {
				function.arguments = result.json
				log.info("Dropped empty arguments from ${function.name}: ${result.dropped.join(', ')}")
			}
		}
		// The message metadata holds the same list Morpheus reads; keep both the same object.
		if (response.message?.metadata instanceof Map) {
			response.message.metadata.put('tool_calls', toolCalls)
		}
	}

	/** The parameters schema of each tool in the request, by tool name. */
	protected static Map<String, Map> toolSchemas(List tools) {
		Map<String, Map> schemas = [:]
		(tools ?: []).each { def tool ->
			Map function = tool instanceof Map && (tool as Map).function instanceof Map ? (tool as Map).function as Map : null
			if (function?.name && function.parameters instanceof Map) {
				schemas.put(function.name.toString(), function.parameters as Map)
			}
		}
		return schemas
	}

	/**
	 * Whether the schema says an empty value means something: the argument is required,
	 * or it is false where the default is true.
	 */
	protected static boolean isMeaningfulEmptyArgument(String name, def value, Map schema) {
		if (!schema) {
			return false
		}
		def required = schema.get('required')
		if (required instanceof Collection && name in (required as Collection)*.toString()) {
			return true
		}
		Map properties = schema.get('properties') instanceof Map ? schema.get('properties') as Map : [:]
		Map property = properties.get(name) instanceof Map ? properties.get(name) as Map : [:]
		return value == false && property.get('default') == true
	}

	/**
	 * The arguments JSON without its empty top-level entries, and the names of those
	 * entries. Anything that is not a JSON object is returned as it is. With the tool's
	 * parameters schema, entries whose empty value means something are kept.
	 */
	protected static Map pruneEmptyArguments(String json, Map schema = null) {
		if (!json?.trim()) {
			return [json: json, dropped: []]
		}
		def parsed
		try {
			parsed = new JsonSlurper().parseText(json)
		} catch (Exception ignored) {
			return [json: json, dropped: []]
		}
		if (!(parsed instanceof Map)) {
			return [json: json, dropped: []]
		}
		List<String> dropped = []
		Map kept = [:]
		(parsed as Map).each { key, value ->
			if (isEmptyArgument(value) && !isMeaningfulEmptyArgument(key.toString(), value, schema)) {
				dropped << key.toString()
			} else {
				kept.put(key, value)
			}
		}
		return [json: dropped ? JsonOutput.toJson(kept) : json, dropped: dropped]
	}

	/** "", 0, false, null, [] and {} - the values a model writes for "not set". */
	protected static boolean isEmptyArgument(def value) {
		if (value == null || value == false) {
			return true
		}
		if (value instanceof CharSequence) {
			return !value.toString().trim()
		}
		if (value instanceof Number) {
			return ((Number) value) == 0
		}
		if (value instanceof Collection) {
			return (value as Collection).isEmpty()
		}
		if (value instanceof Map) {
			return (value as Map).isEmpty()
		}
		return false
	}

	// ------------------------------------------------------------------
	// Model catalog
	// ------------------------------------------------------------------

	/**
	 * The catalog entries that {@link #isListedModel} lets through, less the models
	 * api.openai.com serves only through its Responses API (that host only), narrowed by
	 * Only List These Models: its plain entries first, then its !entries remove what they
	 * match. Neither half of that field is allowed to empty the list.
	 */
	protected List<LlmModel> buildModelsFromApiResponse(LlmIntegration llmIntegration, Map apiResponse) {
		AccountIntegration accountIntegration = llmIntegration?.accountIntegration
		String configuredAllowList = accountIntegration?.getConfigProperty('modelAllowList')?.toString()
		List<Pattern> allowList = parseModelAllowList(configuredAllowList)
		List<Pattern> excludeList = parseModelExcludeList(configuredAllowList)
		boolean openAi = isOpenAi(resolveBaseUrl(accountIntegration))
		LocalDate today = LocalDate.now(ZoneOffset.UTC)
		List<String> responsesOnly = []
		List<Map> candidates = apiResponse?.data instanceof List ? (apiResponse.data as List).findAll { entry ->
			if (!(entry instanceof Map) || !isListedModel(entry as Map, today)) {
				return false
			}
			String id = (entry as Map).id.toString().trim()
			if (openAi && isResponsesOnlyModel(id)) {
				responsesOnly << id
				return false
			}
			return true
		} as List<Map> : []
		if (responsesOnly) {
			log.info("OpenAI-compatible integration ${llmIntegration?.id}: not listing ${responsesOnly.size()} models that " +
				"api.openai.com serves only through its Responses API: ${responsesOnly.sort(false)}")
		}
		List<Map> selected = candidates.findAll { Map entry -> matchesAllowList(entry.id?.toString()?.trim(), allowList) }
		if (allowList && !selected && candidates) {
			// Applied, an allow list that matches nothing removes every model of the
			// integration - which a typo, or a value the edit form mangled, once did.
			// On api.openai.com it can also name only Responses-only models (o3-pro), which
			// are gone by now: say so, since the field holds no typo then.
			List<String> namedResponsesOnly = responsesOnly.findAll { String id -> matchesAllowList(id, allowList) }
			if (namedResponsesOnly) {
				log.warn("OpenAI-compatible integration ${llmIntegration?.id}: Only List These Models '${configuredAllowList}' matches only " +
					"models that api.openai.com serves only through its Responses API (${namedResponsesOnly.sort(false)}) and is ignored, " +
					"so all ${candidates.size()} chat models are listed instead of none")
			} else {
				log.warn("OpenAI-compatible integration ${llmIntegration?.id}: Only List These Models '${configuredAllowList}' matches none of " +
					"${candidates.size()} models and is ignored, so the model list is not emptied")
			}
			selected = candidates
		}
		if (excludeList && selected) {
			List<Map> kept = selected.findAll { Map entry -> !matchesAnyPattern(entry.id?.toString()?.trim(), excludeList) }
			if (kept) {
				selected = kept
			} else {
				// The same guard for the other half of the field: !* or an exclusion that
				// covers every included model would remove every model of the integration.
				log.warn("OpenAI-compatible integration ${llmIntegration?.id}: the !entries of Only List These Models '${configuredAllowList}' " +
					"remove all ${selected.size()} models and are ignored, so the model list is not emptied")
			}
		}
		List<LlmModel> models = []
		selected.each { Map entryMap ->
			String modelId = entryMap.id.toString().trim()
			Map topProvider = entryMap.top_provider instanceof Map ? entryMap.top_provider as Map : [:]
			LlmModel model = new LlmModel()
			// Kept exactly as listed: that is the spelling the endpoint expects back.
			model.code = modelId
			model.externalId = modelId
			// The listed name when the catalog has one (OpenRouter), else the id as it is:
			// api.openai.com and LiteLLM list only ids, and a title-cased id hides which
			// spelling the agent form is talking about.
			model.name = displayName(entryMap, today)
			model.providerCode = PROVIDER_CODE
			model.modelType = 'chat'
			model.contextWindow = toLong(entryMap.context_length) ?: toLong(entryMap.context_window) ?: toLong(topProvider.context_length)
			model.maxOutputTokens = toLong(topProvider.max_completion_tokens) ?: toLong(entryMap.max_output_tokens)
			model.llmIntegration = llmIntegration
			model.enabled = true
			model.metadata = [
				supportsToolUse  : true,
				supportsStreaming: true,
				supportsReasoning: supportedParameters(entryMap).contains('reasoning') || isReasoningModel(modelId),
				supportsVision   : modalities(entryMap, 'input_modalities').contains('image'),
				apiFormat        : 'openai-chat-completions'
			]
			models << model
		}
		models.sort { LlmModel a, LlmModel b -> (a.name ?: '').compareToIgnoreCase(b.name ?: '') }
		return models
	}

	/**
	 * Which catalog entries become Morpheus models: chat models an agent can talk to.
	 *
	 *  - Nothing whose id says it is an embedding, speech, image, moderation, realtime
	 *    or legacy completion model. api.openai.com lists them all under /models with
	 *    no other way to tell them apart.
	 *  - When the catalog says what a model supports (OpenRouter's supported_parameters
	 *    and output_modalities), it has to list {@code tools} and answer in text only.
	 *  - Nothing past its expiration date, when the catalog has one.
	 *  - Only ids matching the allow list, when the integration has one. It narrows the
	 *    list further and never brings back a model the rules above leave out.
	 */
	protected static boolean isListedModel(Map entry, LocalDate today, List<Pattern> allowList = []) {
		String id = entry?.id?.toString()?.trim()
		if (!id) {
			return false
		}
		if (NON_CHAT_MODEL_ID.matcher(id).find() || LEGACY_COMPLETION_MODEL_ID.matcher(id).find()) {
			return false
		}
		List<String> parameters = supportedParameters(entry)
		if (parameters && !parameters.contains('tools')) {
			return false
		}
		List<String> outputs = modalities(entry, 'output_modalities')
		if (outputs && outputs.toSet() != ['text'] as Set) {
			return false
		}
		LocalDate expires = expirationDate(entry)
		if (expires != null && expires.isBefore(today)) {
			return false
		}
		return matchesAllowList(id, allowList)
	}

	protected static boolean matchesAllowList(String id, List<Pattern> allowList) {
		return !allowList || matchesAnyPattern(id, allowList)
	}

	protected static boolean matchesAnyPattern(String id, List<Pattern> patterns) {
		return id && patterns?.any { Pattern pattern -> pattern.matcher(id).matches() }
	}

	/** A model api.openai.com serves only through its Responses API; see RESPONSES_ONLY_MODEL_IDS. */
	protected static boolean isResponsesOnlyModel(String id) {
		return id && RESPONSES_ONLY_MODEL_IDS.any { Pattern pattern -> pattern.matcher(id.trim()).find() }
	}

	/**
	 * The plain entries of Only List These Models as case-insensitive patterns matching a
	 * whole model id, with * as the only wildcard. Empty when the field has none, which
	 * lets every model through.
	 */
	protected static List<Pattern> parseModelAllowList(String configured) {
		return modelFilterEntries(configured).findAll { String entry -> !entry.startsWith('!') }.collect { String glob -> globPattern(glob) }
	}

	/** The entries with ! in front, without the !, as patterns like those of the allow list. */
	protected static List<Pattern> parseModelExcludeList(String configured) {
		return modelFilterEntries(configured).findAll { String entry -> entry.startsWith('!') }
			.collect { String entry -> stripQuotes(entry.substring(1)) }.findAll { it }.collect { String glob -> globPattern(glob) }
	}

	/**
	 * The entries of Only List These Models, split at commas and whitespace. Quotes around
	 * an entry are dropped: a value emptied through the REST API comes back from the edit
	 * form as "". A ! followed by a space still belongs to the entry after it.
	 */
	protected static List<String> modelFilterEntries(String configured) {
		if (!configured?.trim()) {
			return []
		}
		return configured.replaceAll(/!\s+/, '!').split(/[,\s]+/).collect { String token -> stripQuotes(token) }.findAll { it } as List<String>
	}

	protected static String stripQuotes(String token) {
		return token?.replaceAll(/^["']+|["']+$/, '') ?: ''
	}

	protected static Pattern globPattern(String glob) {
		return Pattern.compile(glob.split(/\*/, -1).collect { String part -> Pattern.quote(part) }.join('.*'), Pattern.CASE_INSENSITIVE)
	}

	/** The listed name, with the date a model goes away when that is less than a year off. */
	protected static String displayName(Map entry, LocalDate today) {
		String name = entry.name?.toString()?.trim() ?: entry.id.toString()
		LocalDate expires = expirationDate(entry)
		// Far-off dates are placeholders: OpenRouter lists some models as expiring in 2098.
		if (expires != null && !expires.isAfter(today.plusDays(EXPIRY_NOTICE_DAYS))) {
			return "${name} (expires ${expires})".toString()
		}
		return name
	}

	protected static LocalDate expirationDate(Map entry) {
		String raw = entry?.expiration_date?.toString()?.trim()
		if (!raw) {
			return null
		}
		try {
			return LocalDate.parse(raw.length() > 10 ? raw.substring(0, 10) : raw)
		} catch (DateTimeParseException ignored) {
			return null
		}
	}

	protected static List<String> supportedParameters(Map entry) {
		return entry?.supported_parameters instanceof List ? (entry.supported_parameters as List).collect { it?.toString() } : []
	}

	protected static List<String> modalities(Map entry, String key) {
		Map architecture = entry?.architecture instanceof Map ? entry.architecture as Map : [:]
		return architecture.get(key) instanceof List ? (architecture.get(key) as List).collect { it?.toString() } : []
	}

	// ------------------------------------------------------------------
	// Usage footer and question cost
	// ------------------------------------------------------------------

	/**
	 * Appends what the question cost to a final answer.
	 *
	 * Only final answers are touched. A turn that ends in tool_calls goes back to
	 * the model as history on the next request, so a footer there would sit in its
	 * context - and be billed - on every later turn.
	 */
	protected LlmChatResponse appendUsageFooter(LlmChatResponse response, AccountIntegration accountIntegration) {
		if (!isUsageFooterEnabled(accountIntegration) || response?.message?.content == null) {
			return response
		}
		if (response.finishReason == 'tool_calls' || !response.message.content.toString().trim()) {
			return response
		}
		def questionCost = response.metadata?.get('question_cost')
		if (questionCost instanceof BigDecimal) {
			int requests = toInteger(response.metadata.get('question_requests')) ?: 1
			// In the language of the answer it sits under.
			String language = response.metadata?.get('answer_language')?.toString() ?: answerLanguage(response.message.content.toString())
			String count = requests > 1 ? " (${requestCount(requests, language)})" : ''
			response.message.content = "${response.message.content}\n\n*${costLabel(language)}: ${formatCost(questionCost)}${count}*".toString()
			return response
		}
		LlmTokenUsage usage = response.tokenUsage
		if (usage == null || (usage.inputTokens == null && usage.outputTokens == null)) {
			return response
		}
		List<String> parts = []
		if (usage.inputTokens != null) {
			// prompt_tokens includes the cached ones.
			Integer cached = toInteger(response.metadata?.get('cached_tokens'))
			parts << (cached ? "${formatTokenCount(usage.inputTokens)} input (${formatTokenCount(cached)} cached)" : "${formatTokenCount(usage.inputTokens)} input").toString()
		}
		if (usage.outputTokens != null) {
			parts << "${formatTokenCount(usage.outputTokens)} output".toString()
		}
		// ASCII and italics only: the answer is replayed as history, and the Morpheus
		// chat renderer escapes raw HTML rather than rendering it.
		response.message.content = "${response.message.content}\n\n*Tokens: ${parts.join(', ')}*".toString()
		return response
	}

	/**
	 * Removes usage footers from the end of an answer that is being replayed - the
	 * plugin's own, and any imitation the model wrote.
	 */
	protected static String stripUsageFooter(String content) {
		return content?.replaceFirst(USAGE_FOOTER_PATTERN, '')
	}

	/** Removes an error answer, and everything after its heading, from a replayed answer. */
	protected static String stripErrorAnswer(String content) {
		return content?.replaceFirst(ERROR_ANSWER_PATTERN, '')
	}

	/**
	 * Adds this request's cost to the running total of its question, and hands the
	 * total to the response. A final answer closes the question.
	 */
	protected LlmChatResponse trackQuestionCost(Map requestBody, LlmChatResponse response, def integrationId = null) {
		def cost = response?.metadata?.get('cost')
		if (!(cost instanceof BigDecimal)) {
			return response
		}
		long now = System.currentTimeMillis()
		QUESTION_COSTS.values().removeIf { Map tally -> now - (tally.updated as long) > QUESTION_COST_TTL_MS }
		String key = questionKey(requestBody, integrationId)
		Map tally = QUESTION_COSTS.compute(key) { String ignored, Map existing ->
			[total   : ((existing?.total ?: BigDecimal.ZERO) as BigDecimal) + (cost as BigDecimal),
			 requests: ((existing?.requests ?: 0) as int) + 1,
			 updated : now]
		}
		response.metadata.put('question_cost', tally.total)
		response.metadata.put('question_requests', tally.requests)
		if (response.finishReason != 'tool_calls') {
			QUESTION_COSTS.remove(key)
		}
		return response
	}

	/**
	 * Identifies the question a request belongs to: the model and the conversation up
	 * to the user's latest message. Every tool round of one question repeats exactly
	 * that prefix and only appends to it. Morpheus passes no conversation id. The
	 * integration is part of the key, so two integrations never share a tally, and the
	 * plugin's own U+FFFD note is not: it can turn up in a later round of the same question.
	 */
	protected static String questionKey(Map requestBody, def integrationId = null) {
		List messages = (requestBody?.messages ?: []) as List
		boolean restored = messages.any { def message ->
			message instanceof Map && message.role == 'user' && message.content instanceof CharSequence &&
				message.content.toString().startsWith(RESTORED_QUESTION_NOTE)
		}
		if (restored) {
			// The question was put back after the chat memory dropped it: keep counting on
			// the key its first requests used, so the footer covers the whole question. An
			// ambiguous entry may hold another conversation's key, so it is not used.
			List<Map> entries = knownQuestionEntries(messages, integrationId)
			String original = unsureQuestions(entries) == null ? entries.find { Map entry -> entry.question }?.costKey as String : null
			if (original) {
				return original
			}
		}
		List conversation = messages.findAll { def message -> !isReplacementNote(message) }
		int last = -1
		conversation.eachWithIndex { def message, int index ->
			if (message instanceof Map && message.role == 'user' && message.content instanceof CharSequence) {
				last = index
			}
		}
		return sha256Hex(JsonOutput.toJson([integration: integrationId?.toString(), model: requestBody?.model,
											messages: last >= 0 ? conversation[0..last] : []]))
	}

	protected static boolean isReplacementNote(def message) {
		return message instanceof Map && message.role == 'system' && message.content == REPLACEMENT_CHARACTER_NOTE
	}

	protected static String sha256Hex(String text) {
		return MessageDigest.getInstance('SHA-256').digest(text.getBytes('UTF-8')).encodeHex().toString()
	}

	/**
	 * Where a tool call id is valid: the integration and the agent's system messages, which
	 * Morpheus keeps in its chat memory when it evicts everything else.
	 */
	protected static String questionScope(def integrationId, List messages) {
		List system = (messages ?: []).findAll { def message ->
			message instanceof Map && message.role == 'system' && !isReplacementNote(message)
		}.collect { def message -> (message as Map).content?.toString() }
		return "${integrationId ?: ''}|${sha256Hex(JsonOutput.toJson(system))}".toString()
	}

	/** The text of the latest user message that is a question, not a tool result; null when there is none. */
	protected static String latestQuestion(List messages) {
		String question = null
		(messages ?: []).each { def message ->
			if (message instanceof Map && message.role == 'user' && message.content instanceof CharSequence &&
				message.content.toString().trim()) {
				question = message.content.toString()
			}
		}
		return question?.startsWith(RESTORED_QUESTION_NOTE) ? question.substring(RESTORED_QUESTION_NOTE.length()) : question
	}

	/** Ids of the tool calls an assistant message makes, or the id a tool message answers. */
	protected static List<String> toolCallIds(Map message) {
		if (message?.tool_call_id) {
			return [message.tool_call_id.toString()]
		}
		def calls = message?.tool_calls
		if (!(calls instanceof List)) {
			return []
		}
		(calls as List).findResults { def call -> call instanceof Map && call.id ? call.id.toString() : null } as List<String>
	}

	/**
	 * Maps every tool call of this turn to the question of the request, so the question
	 * can be put back once the chat memory has dropped it. A request that has no question
	 * left and got none back marks the tool calls of this turn instead (see markedEntry).
	 */
	protected static void rememberQuestion(Map requestBody, LlmChatResponse response, def integrationId = null) {
		List messages = requestBody?.messages as List
		String question = latestQuestion(messages)
		def calls = response?.metadata?.get('tool_calls')
		List<String> ids = toolCallIds([tool_calls: calls instanceof List ? calls : null]).findAll { String id -> isDistinctToolCallId(id) }
		if (!ids) {
			return
		}
		long now = System.currentTimeMillis()
		String scope = questionScope(integrationId, messages)
		if (question) {
			String costKey = questionKey(requestBody, integrationId)
			ids.each { String id ->
				QUESTION_BY_TOOL_CALL.compute(toolCallKey(scope, id)) { String ignored, Map existing ->
					clashChecked(existing, [question: question, costKey: costKey, updated: now], now)
				}
			}
		} else {
			// Also when nothing was known of the loop's tool calls (a plugin reload, or only
			// ended marks left): left unmarked, these keys would take the next question
			// another loop stores on them, and this loop would get that question back.
			Set<String> unsure = unsureQuestions(knownQuestionEntries(messages, integrationId), now) ?: ([] as Set<String>)
			ids.each { String id ->
				QUESTION_BY_TOOL_CALL.compute(toolCallKey(scope, id)) { String ignored, Map existing ->
					markedEntry(existing, unsure, now)
				}
			}
		}
		QUESTION_BY_TOOL_CALL.values().removeIf { Map entry -> now - (entry.updated as long) > QUESTION_BY_TOOL_CALL_TTL_MS }
		int excess = QUESTION_BY_TOOL_CALL.size() - QUESTION_BY_TOOL_CALL_MAX
		if (excess > 0) {
			// Drop the oldest entries only: a loop still running keeps its question.
			QUESTION_BY_TOOL_CALL.entrySet().sort { Map.Entry<String, Map> entry -> entry.value.updated as long }
				.take(excess).each { Map.Entry<String, Map> entry -> QUESTION_BY_TOOL_CALL.remove(entry.key) }
		}
	}

	/**
	 * What a key holds once a question is stored on it. The rule is the same in the Anthropic,
	 * OpenRouter and OpenAI-compatible plugins:
	 * - a key nothing was stored on for QUESTION_CLASH_WINDOW_MS takes the new question, a
	 *   marker included;
	 * - the same question again only refreshes the key's time; it keeps its cost key;
	 * - a different question on a key stored on less than the window ago is a clash: the key
	 *   becomes a marker that holds no question, only short hashes of the questions that
	 *   clashed and the time of the last clash;
	 * - a marker stored on less than the window ago stays one, whether its mark still runs or
	 *   has ended: a question among its hashes only refreshes the key's time, and any other
	 *   question is a new clash. So the mark ends one window after the last clash, however
	 *   often the loops that clashed store their own questions again, and the key gives no
	 *   question back until nothing was stored on it for a whole window: either loop may
	 *   still be running.
	 */
	protected static Map clashChecked(Map existing, Map entry, long now) {
		if (existing == null || now - (existing.updated as long) >= QUESTION_CLASH_WINDOW_MS) {
			return entry
		}
		String hash = entryHash(entry)
		if (existing.ambiguous != null) {
			Set<String> clashed = (existing.clashed ?: []) as Set<String>
			return hash in clashed ? [ambiguous: existing.ambiguous, clashed: clashed, updated: now] :
				[ambiguous: now, clashed: withHashes(clashed, [hash]), updated: now]
		}
		String held = entryHash(existing)
		if (held == hash) {
			return existing + [updated: now]
		}
		return [ambiguous: now, clashed: withHashes(held ? [held] : [], [hash]), updated: now]
	}

	/**
	 * What a key holds once a loop whose request has no question left, and got none back,
	 * makes a tool call on it: a marker with the hashes of the questions the loop could not
	 * choose between, if there were any. Without it, a question another loop stores on this
	 * key later would come back into this loop. A marker stored on less than the window ago
	 * that already holds all of these hashes keeps the time of its last clash; every other key
	 * is marked from now, so the loop gets nothing back for the rest of its run.
	 */
	protected static Map markedEntry(Map existing, Set<String> hashes, long now) {
		boolean recent = existing != null && now - (existing.updated as long) < QUESTION_CLASH_WINDOW_MS
		if (recent && existing.ambiguous != null) {
			Set<String> clashed = (existing.clashed ?: []) as Set<String>
			return clashed.containsAll(hashes) ? [ambiguous: existing.ambiguous, clashed: clashed, updated: now] :
				[ambiguous: now, clashed: withHashes(clashed, hashes), updated: now]
		}
		String held = recent ? entryHash(existing) : null
		return [ambiguous: now, clashed: withHashes(held ? [held] : [], hashes), updated: now]
	}

	/** A short hash of the question an entry holds, or null for a marker, which holds none. */
	protected static String entryHash(Map entry) {
		return entry?.question != null ? sha256Hex(entry.question.toString()).substring(0, 16) : null
	}

	/** These hashes and more, the latest QUESTION_CLASH_HASHES_MAX of them. */
	protected static Set<String> withHashes(Collection<String> hashes, Collection<String> more) {
		List<String> all = ((hashes as List<String>) + (more as List<String>)).unique()
		return new LinkedHashSet<String>(all.drop(Math.max(0, all.size() - QUESTION_CLASH_HASHES_MAX)))
	}

	/** True while the last clash on this key is younger than the clash window. */
	protected static boolean isAmbiguous(Map entry, long now = System.currentTimeMillis()) {
		return entry?.ambiguous != null && now - (entry.ambiguous as long) < QUESTION_CLASH_WINDOW_MS
	}

	/**
	 * The hashes of the questions a request's known tool calls belong to, when they do not name
	 * exactly one: one of them is marked, or they hold different questions. Null when they
	 * name one question or none. The tool calls left in a request whose question the chat
	 * memory dropped all belong to one tool loop, so a second question among them was stored
	 * by another loop.
	 */
	protected static Set<String> unsureQuestions(List<Map> entries, long now = System.currentTimeMillis()) {
		boolean marked = false
		Set<String> hashes = new LinkedHashSet<>()
		(entries ?: []).each { Map entry ->
			if (isAmbiguous(entry, now)) {
				marked = true
				hashes.addAll((entry.clashed ?: []) as Set<String>)
			} else if (entryHash(entry)) {
				hashes << entryHash(entry)
			}
		}
		return marked || hashes.size() > 1 ? hashes : null
	}

	/**
	 * Only ids that look random are trusted. The map is shared by every user of an integration
	 * and agent, and a backend that numbers its tool calls (call_0, functions.list_servers:0) would
	 * otherwise hand one conversation another conversation's question.
	 */
	protected static boolean isDistinctToolCallId(String id) {
		return id != null && id.length() >= 16 && !(id ==~ /.*[:_.\-]\d{1,4}/)
	}

	protected static String toolCallKey(String scope, String id) {
		return "${scope}|${id}".toString()
	}

	/** The remembered entries of every known tool call in these messages, within their scope, in order, each once. */
	protected static List<Map> knownQuestionEntries(List messages, def integrationId = null) {
		long now = System.currentTimeMillis()
		String scope = questionScope(integrationId, messages)
		Map<String, Map> entries = [:]
		for (def message : (messages ?: [])) {
			if (!(message instanceof Map)) {
				continue
			}
			for (String id : toolCallIds(message as Map)) {
				String key = toolCallKey(scope, id)
				Map entry = isDistinctToolCallId(id) ? QUESTION_BY_TOOL_CALL.get(key) : null
				if (entry && now - (entry.updated as long) <= QUESTION_BY_TOOL_CALL_TTL_MS) {
					entries.put(key, entry)
				}
			}
		}
		return entries.values() as List<Map>
	}

	/**
	 * Puts the question back, after the system messages, into a request that has none
	 * left: Morpheus evicted it from its chat memory, but the tool calls that worked on
	 * it are still there. Returns true when a question was restored. Nothing is restored
	 * while one of its tool calls is marked, or when they hold different questions: the
	 * question could be another conversation's.
	 */
	protected static boolean restoreLostQuestion(List<Map> messages, def integrationId = null) {
		if (!messages || latestQuestion(messages)) {
			return false
		}
		List<Map> entries = knownQuestionEntries(messages, integrationId)
		if (unsureQuestions(entries) != null) {
			// The questions stay out of the log.
			log.info('Not restoring a dropped question: its tool calls belong to more than one question, so it could be another conversation\'s')
			return false
		}
		String question = entries.find { Map entry -> entry.question }?.question as String
		if (!question) {
			return false
		}
		int position = 0
		while (position < messages.size() && messages[position].role == 'system') {
			position++
		}
		messages.add(position, [role: 'user', content: RESTORED_QUESTION_NOTE + question])
		return true
	}

	/** en, de or pl - whichever the answer reads as; English when in doubt. */
	protected static String answerLanguage(String text) {
		String lower = (text ?: '').toLowerCase()
		List<String> words = lower.findAll(/\p{L}+/)
		Map<String, Integer> scores = LANGUAGE_MARKERS.collectEntries { String language, Set<String> markers ->
			String letters = LANGUAGE_LETTERS[language]
			[(language): (words.count { it in markers } as int) + (letters && lower =~ letters ? 2 : 0)]
		}
		Map.Entry<String, Integer> best = scores.max { it.value }
		return best.value > scores.en ? best.key : 'en'
	}

	protected static String costLabel(String language) {
		return [de: 'Kosten', pl: 'Koszt'][language] ?: 'Cost'
	}

	/** "5 requests", with the plural form each language uses for that number. */
	protected static String requestCount(int count, String language) {
		String noun
		if (language == 'de') {
			noun = 'Anfragen'
		} else if (language == 'pl') {
			int ones = count % 10
			int tens = count % 100
			noun = ones >= 2 && ones <= 4 && !(tens >= 12 && tens <= 14) ? 'zapytania' : 'zapytań'
		} else {
			noun = 'requests'
		}
		return "${count} ${noun}".toString()
	}

	protected static String formatCost(BigDecimal cost) {
		if (cost > 0 && cost < 0.0001) {
			return '<$0.0001'
		}
		return '$' + cost.setScale(4, RoundingMode.HALF_UP).toPlainString()
	}

	protected static String formatTokenCount(Integer value) {
		return String.format(Locale.US, '%,d', value ?: 0)
	}

	/** Where the first U+FFFD sits: message index, role and a short ASCII-safe excerpt around it. */
	protected static String describeReplacementContext(List messages) {
		for (int index = 0; index < (messages?.size() ?: 0); index++) {
			Map message = messages[index] instanceof Map ? messages[index] as Map : [:]
			String text = message.content instanceof CharSequence ? message.content.toString() : null
			if (text?.contains('�')) {
				int at = text.indexOf('�')
				String excerpt = text.substring(Math.max(0, at - 24), Math.min(text.length(), at + 24))
				String safe = excerpt.collect { String ch -> (ch.charAt(0) as int) in 0x20..0x7E ? ch : String.format('<U+%04X>', ch.charAt(0) as int) }.join()
				return "first in message ${index}, role ${message.role}: ${safe}"
			}
		}
		return 'not located'
	}

	protected static int countReplacementChars(Object value) {
		if (value instanceof CharSequence) {
			return value.toString().count('�')
		}
		if (value instanceof Map) {
			return (value as Map).values().sum(0) { countReplacementChars(it) } as int
		}
		if (value instanceof List) {
			return (value as List).sum(0) { countReplacementChars(it) } as int
		}
		return 0
	}

	// ------------------------------------------------------------------
	// Helpers
	// ------------------------------------------------------------------

	/**
	 * The key of the stored credential when the integration has one, else the local field.
	 *
	 * Morpheus does not always hand the stored credential over. An update through
	 * PUT /api/integrations/<id> arrives with credentialData unloaded, and the local
	 * servicePassword - whatever was once typed into the hidden local field - won
	 * (verified on 9.0.1). The credential is then loaded explicitly, the way cloud
	 * plugins load theirs.
	 */
	protected String resolveApiKey(AccountIntegration accountIntegration) {
		Map handedOver = accountIntegration.credentialData
		if (!handedOver?.password) {
			// Not only when credentialData is null: 0.1.0-rc.3 checked for exactly that and
			// the REST API update still failed, so the check is on the key itself.
			AccountCredential credential = null
			String lookup
			try {
				credential = loadAccountCredential(accountIntegration)
				lookup = credential?.data?.password ? 'stored credential found' : (credential ? 'stored credential without a password' : 'no stored credential')
			} catch (Exception e) {
				lookup = "lookup failed: ${e.message}"
			}
			if (credential?.data?.password) {
				accountIntegration.credentialData = credential.data
				accountIntegration.credentialLoaded = true
			}
			logCredentialDiagnosis(accountIntegration, handedOver, lookup)
		}
		return accountIntegration.credentialData?.password ?: accountIntegration.serviceToken ?: accountIntegration.servicePassword
	}

	// Integrations whose credential handover has been logged, so a Local Credentials
	// integration does not write the line on every chat request.
	protected static final Set<String> CREDENTIAL_DIAGNOSED = ConcurrentHashMap.newKeySet()

	/** What Morpheus handed over and what the lookup found - never a key. Once per integration and outcome. */
	protected void logCredentialDiagnosis(AccountIntegration accountIntegration, Map handedOver, String lookup) {
		String data = handedOver == null ? 'null' : (handedOver.isEmpty() ? 'empty' : "keys ${handedOver.keySet().sort()}")
		String line = "OpenAI-compatible integration ${accountIntegration.id}: credentialData ${data}, credentialLoaded ${accountIntegration.credentialLoaded}, " +
			"${lookup}, local key ${accountIntegration.servicePassword ? 'set' : 'empty'}"
		if (CREDENTIAL_DIAGNOSED.add("${accountIntegration.id}|${line}".toString())) {
			log.info(line)
		}
	}

	/** The appliance lookup, on its own so tests can answer it. Null for Local Credentials. */
	protected AccountCredential loadAccountCredential(AccountIntegration accountIntegration) {
		return morpheusContext?.services?.accountCredential?.loadCredentials(accountIntegration)
	}

	/**
	 * The base URL the API paths are appended to: the configured URL without
	 * surrounding whitespace, trailing slashes or a pasted endpoint path. Nothing is
	 * added: whether the API sits under /v1, /api/v1 or nowhere is the endpoint's
	 * business, and validation names the URL when /models is not there.
	 */
	protected String resolveBaseUrl(AccountIntegration accountIntegration) {
		String url = accountIntegration?.serviceUrl?.trim()
		if (!url) {
			return DEFAULT_API_URL
		}
		return url.replaceAll('/+$', '').replaceAll('/(chat/completions|models)$', '').replaceAll('/+$', '')
	}

	/**
	 * The configured default is a floor: Morpheus asks for 1000 output tokens on every chat
	 * request, which would otherwise always win. A larger request is kept; without a configured
	 * default the request goes out as asked, or without a limit.
	 */
	protected static Integer resolveMaxTokens(Integer requested, Integer configured) {
		Integer asked = (requested != null && requested > 0) ? requested : null
		if (configured == null) {
			return asked
		}
		return (asked != null && asked > configured) ? asked : configured
	}

	/** Whether this model at this endpoint has refused the parameter before. */
	protected static boolean isRejectedParameter(String baseUrl, String model, String parameter) {
		return REJECTED_PARAMETERS.contains(rejectedParameterKey(baseUrl, model, parameter))
	}

	/** Null when nothing usable is configured, so each model keeps its own maximum. */
	protected Integer resolveDefaultMaxOutputTokens(AccountIntegration accountIntegration) {
		Integer parsed = toInteger(accountIntegration?.getConfigProperty('maxOutputTokens'))
		return (parsed != null && parsed > 0) ? parsed : null
	}

	/** low, medium or high; null for the model's own default. */
	protected String resolveReasoningEffort(AccountIntegration accountIntegration) {
		String configured = accountIntegration?.getConfigProperty('reasoningEffort')?.toString()?.trim()?.toLowerCase()
		if (!configured || configured == REASONING_EFFORT_DEFAULT) {
			return null
		}
		if (configured in REASONING_EFFORTS) {
			return configured
		}
		log.warn("Ignoring unknown reasoning effort '${configured}'; sending none")
		return null
	}

	/** Checkbox config values arrive as 'on'/'true'/true depending on the caller. */
	protected static boolean toBoolean(def value, boolean defaultValue) {
		if (value == null) {
			return defaultValue
		}
		if (value instanceof Boolean) {
			return (Boolean) value
		}
		String raw = value.toString().trim().toLowerCase()
		if (!raw) {
			return defaultValue
		}
		return raw in ['on', 'true', 'yes', '1']
	}

	protected boolean isUsageFooterEnabled(AccountIntegration accountIntegration) {
		return toBoolean(accountIntegration?.getConfigProperty('usageFooter'), false)
	}

	/** On unless unticked: integrations saved before the option existed have no value for it. */
	protected boolean isChatErrorsEnabled(AccountIntegration accountIntegration) {
		return toBoolean(accountIntegration?.getConfigProperty('chatErrors'), true)
	}

	/** On unless unticked, for the same reason. */
	protected boolean isDropEmptyToolArgumentsEnabled(AccountIntegration accountIntegration) {
		return toBoolean(accountIntegration?.getConfigProperty('dropEmptyToolArguments'), true)
	}

	protected boolean isNetworkProxyEnabled(AccountIntegration accountIntegration) {
		return toBoolean(accountIntegration?.getConfigProperty('useNetworkProxy'), false)
	}



	/**
	 * The proxy this integration routes through, or null for a direct connection.
	 *
	 * Resolved per call rather than cached: an administrator who repoints the
	 * proxy, or edits its host, expects the next request to use it. Morpheus
	 * stores the selection as the proxy's id.
	 */
	protected NetworkProxy resolveNetworkProxy(AccountIntegration accountIntegration) {
		// The checkbox is the authority, not the dropdown. Morpheus 9.0.1 offers no
		// empty entry in that dropdown, so a selection can be changed but never
		// removed - without this gate, choosing a proxy once would be permanent.
		if (!isNetworkProxyEnabled(accountIntegration)) {
			return null
		}
		Long proxyId = toLong(accountIntegration?.getConfigProperty('networkProxy'))
		if (!proxyId) {
			return null
		}
		try {
			NetworkProxy proxy = loadNetworkProxy(proxyId)
			if (!proxy) {
				log.warn("Configured network proxy ${proxyId} no longer exists; connecting directly")
			}
			return proxy
		} catch (Exception e) {
			log.warn("Could not load network proxy ${proxyId}: ${e.message}")
			return null
		}
	}

	/**
	 * The appliance lookup, kept on its own so tests exercise the real gating
	 * and id handling around it rather than replacing the lot.
	 */
	protected NetworkProxy loadNetworkProxy(Long proxyId) {
		return morpheusContext?.services?.network?.networkProxy?.get(proxyId)
	}

	/** Caller options plus the proxy, for any call that leaves the appliance. */
	protected Map buildClientOpts(AccountIntegration accountIntegration, Map opts = [:]) {
		Map clientOpts = new LinkedHashMap(opts ?: [:])
		NetworkProxy proxy = resolveNetworkProxy(accountIntegration)
		if (proxy) {
			clientOpts.put(OpenAiApiService.NETWORK_PROXY_KEY, proxy)
		}
		return clientOpts
	}

	/**
	 * Client options for a chat request: {@link #buildClientOpts} plus a client scope key, so
	 * every round of a tool loop and every later question on this integration reuses one pooled
	 * HTTP client and its open connections instead of a new TCP and TLS handshake per request.
	 *
	 * Morpheus passes no scope key of its own. The key carries everything the pooled client
	 * fixes when it is first built: the base URL and the proxy. A changed URL or proxy therefore
	 * gets a new client; the old one is closed once it has been idle for the session TTL. Only
	 * chat requests share it: they all use the same timeouts, which the client also fixes.
	 */
	protected Map buildChatClientOpts(AccountIntegration accountIntegration, Map opts = [:]) {
		Map clientOpts = buildClientOpts(accountIntegration, opts)
		if (!clientOpts.get(OpenAiApiService.CLIENT_SCOPE_KEY)) {
			NetworkProxy proxy = clientOpts.get(OpenAiApiService.NETWORK_PROXY_KEY) as NetworkProxy
			String proxyPart = proxy ? "${proxy.id ?: ''}@${proxy.proxyHost ?: ''}:${proxy.proxyPort ?: ''}" : 'direct'
			clientOpts.put(OpenAiApiService.CLIENT_SCOPE_KEY,
				"chat:${accountIntegration?.id ?: 'new'}:${resolveBaseUrl(accountIntegration)}:${proxyPart}".toString())
		}
		return clientOpts
	}

	protected static Long toLong(def value) {
		if (value == null) {
			return null
		}
		if (value instanceof Number) {
			return ((Number) value).longValue()
		}
		try {
			String raw = value.toString().trim()
			return raw ? Long.parseLong(raw) : null
		} catch (Exception ignored) {
			return null
		}
	}

	protected static Integer toInteger(def value) {
		if (value == null) {
			return null
		}
		if (value instanceof Number) {
			return ((Number) value).intValue()
		}
		try {
			String raw = value.toString().trim()
			return raw ? Integer.parseInt(raw) : null
		} catch (Exception ignored) {
			return null
		}
	}

	/**
	 * Connection failures before any answer, worth one more try. Not read timeouts:
	 * a completion that ran into the five-minute limit would only run into it again.
	 */
	protected static boolean isRetryableError(String message) {
		String msg = message?.toLowerCase() ?: ''
		return msg.contains('failed to respond') || msg.contains('connection reset') || msg.contains('broken pipe') ||
			msg.contains('nohttpresponse') || msg.contains('stream closed') || msg.contains('connect timed out')
	}
}
