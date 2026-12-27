package com.github.topi314.lavasrc.deezer;

import com.github.topi314.lavasrc.LavaSrcTools;
import com.sedmelluq.discord.lavaplayer.tools.JsonBrowser;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCookieStore;
import org.apache.http.util.EntityUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

public class DeezerTokenTracker {

	private static final Logger log = LoggerFactory.getLogger(DeezerTokenTracker.class);

	private final DeezerAudioSourceManager sourceManager;


	private final String remoteArlPass;
	private String arl;
	private String remoteArlUrl;

	private Tokens tokens;


	public DeezerTokenTracker(DeezerAudioSourceManager sourceManager, String arl) {
		this(sourceManager, arl, null, null);
	}

	public DeezerTokenTracker(DeezerAudioSourceManager sourceManager, @Nullable String arl, @Nullable String remoteArlUrl, @Nullable String remoteArlPass) {
		this.sourceManager = sourceManager;
		this.remoteArlUrl = remoteArlUrl == null || remoteArlUrl.isBlank() ? null : remoteArlUrl;
		this.remoteArlPass = remoteArlPass;
		if (this.remoteArlUrl == null && (arl == null || arl.isEmpty())) {
			throw new NullPointerException("Deezer arl or remoteArl url must be set");
		}
		// the remote arl takes priority
		this.arl = this.remoteArlUrl == null ? arl : null;
	}

	public String getArl() {
		// a remote arl is kept until deezer rejects it, DeezerAudioTrack then fetches a new one
		if (this.arl != null) {
			return this.arl;
		}
		try {
			return this.fetchRemoteArl(null);
		} catch (IOException e) {
			throw new RuntimeException("Failed to get arl from remote arl service", e);
		}
	}

	public boolean isRemoteArl() {
		return this.remoteArlUrl != null;
	}

	// not using LavaSrcTools.fetchResponseAsJson because it writes the response, and thus the arl, to the debug log
	String fetchRemoteArl(@Nullable String invalidArl) throws IOException {
		var request = new HttpPost(this.remoteArlUrl + (this.remoteArlUrl.endsWith("/") ? "" : "/") + "generate");
		if (this.remoteArlPass != null && !this.remoteArlPass.isEmpty()) {
			request.setHeader("Authorization", this.remoteArlPass);
		}
		var body = JsonBrowser.newMap();
		if (invalidArl != null) {
			body.put("invalid_token", invalidArl);
		}
		request.setEntity(new StringEntity(body.format(), ContentType.APPLICATION_JSON));

		try (var httpInterface = this.sourceManager.getHttpInterface(); var response = httpInterface.execute(request)) {
			var data = EntityUtils.toString(response.getEntity());
			var statusCode = response.getStatusLine().getStatusCode();
			if (statusCode != 200) {
				throw new IOException("Remote arl service responded with status code " + statusCode + ": " + data);
			}
			var remoteArl = JsonBrowser.parse(data).get("token").text();
			if (remoteArl == null || remoteArl.isEmpty()) {
				throw new IOException("Remote arl service did not return a token");
			}
			// the service may hand out the same arl again, so only log when it changed
			if (!remoteArl.equals(this.arl)) {
				log.info("Received new arl from remote arl service");
				this.arl = remoteArl;
			}
			return remoteArl;
		}
	}

	public void setArl(String arl) {
		if (arl == null || arl.isEmpty()) {
			throw new NullPointerException("Deezer arl must be set");
		}
		this.arl = arl;
		// an explicitly set arl replaces the remote one
		this.remoteArlUrl = null;
	}

	private void refreshSession() throws IOException {
		try (var httpInterface = sourceManager.getHttpInterface()) {
			var cookieStore = new BasicCookieStore();
			httpInterface.getContext().setCookieStore(cookieStore);
			httpInterface.getContext().setRequestConfig(
				RequestConfig.copy(httpInterface.getContext().getRequestConfig())
					.setCookieSpec(CookieSpecs.STANDARD)
					.build()
			);

			var getUserToken = new HttpPost(DeezerAudioSourceManager.PRIVATE_API_BASE + "?method=deezer.getUserData&input=3&api_version=1.0&api_token=");
			var json = LavaSrcTools.fetchResponseAsJson(httpInterface, getUserToken);
			DeezerAudioSourceManager.checkResponse(json, "Failed to get user token");

			String sessionID = null;
			String dzrUniqId = null;
			for (var cookie : cookieStore.getCookies()) {
				switch (cookie.getName()) {
					case "sid":
						sessionID = cookie.getValue();
						break;
					case "dzr_uniq_id":
						dzrUniqId = cookie.getValue();
						break;
				}
			}

			if (sessionID == null) {
				throw new IOException("Failed to find sid cookie");
			}
			if (dzrUniqId == null) {
				throw new IOException("Failed to find dzr uniq id cookie");
			}

			this.tokens = new Tokens(
				sessionID,
				dzrUniqId,
				json.get("results").get("checkForm").text(),
				json.get("results").get("USER").get("OPTIONS").get("license_token").text(),
				Instant.now().plus(3600, ChronoUnit.SECONDS)
			);
		}
	}

	public Tokens getTokens() throws IOException {
		if (this.tokens == null || Instant.now().isAfter(this.tokens.expireAt)) {
			this.refreshSession();
		}
		return this.tokens;
	}

	public static class Tokens {
		public String sessionId;
		public String dzrUniqId;
		public String api;
		public String license;
		public Instant expireAt;

		public Tokens(String sessionId, String dzrUniqId, String api, String license, Instant expireAt) {
			this.sessionId = sessionId;
			this.dzrUniqId = dzrUniqId;
			this.api = api;
			this.license = license;
			this.expireAt = expireAt;
		}
	}
}
