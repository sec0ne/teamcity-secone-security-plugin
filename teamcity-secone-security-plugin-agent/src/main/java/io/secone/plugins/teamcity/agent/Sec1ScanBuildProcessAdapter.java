package io.secone.plugins.teamcity.agent;

import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.APPLY_THRESHOLD;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.CREDENTIALS_ID;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.CRITICAL;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.HIGH;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.LOW;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.MEDIUM;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.SEC1_API_KEY;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.TEAM_ID;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.TEAM_ID_ENV;
import static io.secone.plugins.teamcity.common.Sec1SecurityConstants.STATUS_ACTION;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.jetbrains.annotations.NotNull;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.util.CollectionUtils;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import jetbrains.buildServer.RunBuildException;
import jetbrains.buildServer.agent.AgentRunningBuild;
import jetbrains.buildServer.agent.BuildProgressLogger;
import jetbrains.buildServer.agent.BuildRunnerContext;
import jetbrains.buildServer.agent.artifacts.ArtifactsWatcher;

public class Sec1ScanBuildProcessAdapter extends Sec1AbstractBuildProcessAdapter {

	private static final String API_CONTEXT = "/rest/foss";

	private static final String API_ENDPOINT = "https://api.sec1.io";

	private static final String SCAN_API = "/scan/file";

	private static final String SUPPORTED_MANIFEST = "/supported-manifest";

	private static final String API_KEY_HEADER = "sec1-api-key";

	private static final String TEAM_ID_HEADER = "sec1-team-id";

	public static BuildProgressLogger publicProgressLogger;

	public Sec1ScanBuildProcessAdapter(@NotNull final ArtifactsWatcher artifactsWatcher,
			@NotNull final AgentRunningBuild build, @NotNull final BuildRunnerContext context,
			@NotNull final BuildProgressLogger progressLogger) throws RunBuildException {
		super(artifactsWatcher, build, context, progressLogger);

		publicProgressLogger = progressLogger;
	}

	@Override
	protected void runProcess() throws RunBuildException {
		try {
			if (!isInterrupted()) {
				scanRequestHandler(runnerParameters);
			} else {
				throw new RunBuildException("Scan request is interrupted.");
			}
		} catch (Exception e) {
			throw new RunBuildException(e);
		}
	}

	private void scanRequestHandler(Map<String, String> runnerParameters) throws Exception {

		String sec1ApiKey = runnerParameters.get(SEC1_API_KEY);

		if (StringUtils.isBlank(sec1ApiKey)) {
			throw new RunBuildException("Sec1 API key not configured. Please check your configuration.");
		}

		String workingDir = context.getConfigParameters().get("teamcity.build.workingDir");
		String scmUrl = "";
		if (StringUtils.isNotBlank(workingDir)) {
			scmUrl = getGitUrl(workingDir);
		}

		// getGitUrl(context);
		boolean applyThreshold = Boolean.parseBoolean(runnerParameters.get(APPLY_THRESHOLD));

		logMessage("==================== SEC1 SCAN CONFIG ====================");
		logMessage("SCM Url                " + scmUrl);
		logMessage("Threshold Enabled      " + applyThreshold);

		String teamId = getTeamId(context);
		if (StringUtils.isNotBlank(teamId)) {
			logMessage("Team Id                " + teamId);
		}

		String critical = runnerParameters.get(CRITICAL);
		String high = runnerParameters.get(HIGH);
		String medium = runnerParameters.get(MEDIUM);
		String low = runnerParameters.get(LOW);

		if (applyThreshold) {
			logMessage("Threshold Values       " + "Critical " + (StringUtils.isNotBlank(critical) ? critical : "NA")
					+ "," + " High " + (StringUtils.isNotBlank(high) ? high : "NA") + "," + " Medium "
					+ (StringUtils.isNotBlank(medium) ? medium : "NA") + "," + " Low "
					+ (StringUtils.isNotBlank(low) ? low : "NA"));
		}

		JSONObject inputParamsMap = new JSONObject();
		inputParamsMap.put("location", scmUrl);

		StringBuilder appName = new StringBuilder();
		if (StringUtils.isBlank(scmUrl)) {
			throw new RunBuildException("SCM Url not configured. Please check your configuration.");
		}
		try {
			appName.append(getSubUrl(scmUrl));
		} catch (Exception ex) {
			logMessage("Error - extracting app name from url =>" + ex);
			logMessage("Issue extracting app name from url, setting it to default");
			appName = new StringBuilder(scmUrl);
		}
		inputParamsMap.put("urlType", "github");
		inputParamsMap.put("appName", appName);
		inputParamsMap.put("source", "teamcity");
		inputParamsMap.put("dirScan", true);
		String accessTokenStr = getCredentials(context);

		if (StringUtils.isNotBlank(accessTokenStr)) {
			inputParamsMap.put("accessToken", accessTokenStr);
		}

		String scanUrl = API_ENDPOINT + API_CONTEXT + SCAN_API;

		String manifestUrl = API_ENDPOINT + API_CONTEXT + SUPPORTED_MANIFEST;

		List<String> supportedManifestList = getSupportedManifest(manifestUrl, sec1ApiKey);

		if (!CollectionUtils.isEmpty(supportedManifestList)) {
			List<File> scanFileList = findFilesInDirectory(workingDir, supportedManifestList);
			// logMessage("Files to be scanned : " + scanFileList);
			if (CollectionUtils.isEmpty(scanFileList)) {
				throw new RunBuildException(
						"No supported manifest found. Supported manifest list : " + supportedManifestList);
			}
			try {
				ResponseEntity<String> responseEntity = scanFiles(scanUrl, scanFileList, inputParamsMap.toString(),
						sec1ApiKey, teamId);
				JSONObject responseJson = new JSONObject(responseEntity.getBody());
				if (responseJson.has("cveCountDetails")) {
					int criticalFinding = responseJson.optJSONObject("cveCountDetails") != null
							? responseJson.getJSONObject("cveCountDetails").optInt("CRITICAL")
							: 0;
					int highFinding = responseJson.optJSONObject("cveCountDetails") != null
							? responseJson.getJSONObject("cveCountDetails").optInt("HIGH")
							: 0;
					int mediumFinding = responseJson.optJSONObject("cveCountDetails") != null
							? responseJson.getJSONObject("cveCountDetails").optInt("MEDIUM")
							: 0;
					int lowFinding = responseJson.optJSONObject("cveCountDetails") != null
							? responseJson.getJSONObject("cveCountDetails").optInt("LOW")
							: 0;

					logMessage("==================== SEC1 SCAN RESULT ====================");
					if (StringUtils.isBlank(responseJson.optString("errorMessage"))) {
						logMessage("Vulnerabilities Found  " + "Critical " + criticalFinding + "," + " High "
								+ highFinding + "," + " Medium " + mediumFinding + "," + " Low " + lowFinding);
						logMessage("RAG Status             " + responseJson.optString("overallRagStatus"));
						logMessage("Report Url             " + responseJson.optString("reportUrl"));

						// logMessage("=====================================================");

						if (applyThreshold) {
							try {
								if (criticalFinding != 0 && StringUtils.isNotBlank(critical)
										&& NumberUtils.isDigits(critical)
										&& criticalFinding >= Integer.parseInt(critical)) {
									String message = "Critical Vulnerability Threshold breached.";
									failBuildOnThresholdBreach(message);
								}
								if (highFinding != 0 && StringUtils.isNotBlank(high) && NumberUtils.isDigits(high)
										&& highFinding >= Integer.parseInt(high)) {
									String message = "High Vulnerability Threshold breached.";
									failBuildOnThresholdBreach(message);
								}
								if (mediumFinding != 0 && StringUtils.isNotBlank(medium) && NumberUtils.isDigits(medium)
										&& mediumFinding >= Integer.parseInt(medium)) {
									String message = "Medium Vulnerability Threshold breached.";
									failBuildOnThresholdBreach(message);
								}
								if (lowFinding != 0 && StringUtils.isNotBlank(low) && NumberUtils.isDigits(low)
										&& lowFinding >= Integer.parseInt(low)) {
									String message = "Low Vulnerability Threshold breached.";
									failBuildOnThresholdBreach(message);
								}
							} catch (NumberFormatException ex) {
								throw new RunBuildException(
										"Check values configured for vulnerability threshold. Only numbers are allowed.");
							}
						}
					} else {
						logError("Error Details : " + responseJson.optString("errorMessage"));
					}
				}
			} catch (HttpClientErrorException ex) {
				logError("Error Details : " + ex.getResponseBodyAsString());
				if (StringUtils.isNotBlank(teamId) && ex.getStatusCode().value() == 403) {
					// Otherwise the build passes although nothing was scanned.
					throw new RunBuildException("The scan was refused. Check the Sec1 Team ID " + teamId + ".");
				}
				logMessage("Check your API Key.");
			} catch (HttpServerErrorException ex) {
				try {
					JSONObject responseJson = new JSONObject(ex.getResponseBodyAsString());
					logError("Error Details : " + responseJson.optString("errorMessage"));
				} catch (Exception e) {
					throw new RunBuildException("Scan failed. Issue while getting result.");
				}
			}
		}
	}

	private String getSubUrl(String scmUrl) throws MalformedURLException {
		URL apiUrl = new URL(scmUrl);

		int subUrlLocation = StringUtils.indexOf(scmUrl, apiUrl.getHost()) + apiUrl.getHost().length() + 1;
		if (apiUrl.getPort() != -1) {
			subUrlLocation = StringUtils.indexOf(scmUrl, apiUrl.getHost()) + apiUrl.getHost().length()
					+ String.valueOf(apiUrl.getPort()).length() + 1;
		}
		return StringUtils.substring(scmUrl, subUrlLocation);
	}

	/** The build step's team id, else the SEC1_TEAM_ID environment variable of the build. */
	private String getTeamId(BuildRunnerContext context) {
		String teamId = context.getRunnerParameters().get(TEAM_ID);
		if (StringUtils.isBlank(teamId)) {
			teamId = context.getBuildParameters().getEnvironmentVariables().get(TEAM_ID_ENV);
		}
		return StringUtils.trimToNull(teamId);
	}

	private String getCredentials(BuildRunnerContext context) {

		String credentialsId = context.getRunnerParameters().get(CREDENTIALS_ID);
		String credentials = "";
		if (StringUtils.isBlank(credentialsId)) {
			credentials = context.getBuildParameters().getEnvironmentVariables().get("accessToken");
		} else {
			credentials = context.getConfigParameters().get(credentialsId);
		}
		return credentials;
	}

	private void failBuildOnThresholdBreach(String message) throws RunBuildException {
		String statusAction = runnerParameters.get(STATUS_ACTION);
		if (StringUtils.isNotBlank(statusAction)) {
			if (StringUtils.equalsIgnoreCase(statusAction, "fail")) {
				throw new RunBuildException(message + " Failing the build.");
			} else {
				logMessage(message);
			}
		} else {
			throw new RunBuildException(message + " Failing the build.");
		}
	}

	private void logMessage(String message) {
		progressLogger.message(message);
	}

	private void logError(String message) {
		progressLogger.error(message);
	}

	private String getGitUrl(String repositoryPath) {
		String gitConfigPath = repositoryPath + File.separator + ".git" + File.separator + "config";

		try (BufferedReader reader = new BufferedReader(new FileReader(gitConfigPath))) {
			String line;
			boolean inRemoteSection = false;

			while ((line = reader.readLine()) != null) {
				if (line.trim().equals("[remote \"origin\"]")) {
					inRemoteSection = true;
				}
				if (inRemoteSection && line.trim().startsWith("url")) {
					String[] parts = line.split("=");
					if (parts.length == 2) {
						String rawUrl = parts[1].trim();
						return removeCredentialsFromGitUrl(rawUrl);
					}
				}
				if (inRemoteSection && line.trim().startsWith("[") && !line.trim().equals("[remote \"origin\"]")) {
					break;
				}
			}
		} catch (Exception e) {

		}
		return null;
	}

	private String removeCredentialsFromGitUrl(String rawUrl) {
		try {
			URI uri = new URI(rawUrl);
			String userInfo = uri.getUserInfo();

			if (userInfo != null) {
				return rawUrl.replace(userInfo + "@", "");
			}
		} catch (URISyntaxException e) {
			e.printStackTrace();
		}

		return rawUrl;
	}

	private List<File> findFilesInDirectory(String directoryPath, List<String> targetFileNames) {
		List<File> matchingFiles = new ArrayList<>();

		File directory = new File(directoryPath);
		File[] files = directory.listFiles();

		if (files != null) {
			for (File file : files) {
				if (file.isFile() && targetFileNames.contains(file.getName())) {
					matchingFiles.add(file);
				}
			}
		}
		return matchingFiles;
	}

	private ResponseEntity<String> scanFiles(String apiUrl, List<File> fileList, String requestParameter,
			String sec1ApiKey, String teamId) throws IOException {

		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.MULTIPART_FORM_DATA);
		headers.set(API_KEY_HEADER, sec1ApiKey);
		if (StringUtils.isNotBlank(teamId)) {
			headers.set(TEAM_ID_HEADER, teamId);
		}

		MultipartBodyBuilder multipartBodyBuilder = new MultipartBodyBuilder();
		multipartBodyBuilder.part("request", requestParameter);

		// List<ByteArrayResource> byteArrayResources = prep(fileList);
		for (File file : fileList) {
			Resource resource = new FileSystemResource(file);
			multipartBodyBuilder.part("file", resource);
		}
		MultiValueMap<String, HttpEntity<?>> multipartBody = multipartBodyBuilder.build();

		// Create the request entity
		HttpEntity<MultiValueMap<String, HttpEntity<?>>> requestEntity = new HttpEntity<>(multipartBody, headers);

		// Send the request
		RestTemplate restTemplate = new RestTemplate();

		return restTemplate.exchange(apiUrl, HttpMethod.POST, requestEntity, String.class);

	}

	private List<String> getSupportedManifest(String apiUrl, String apiKey) throws RunBuildException {
		HttpHeaders headers = new HttpHeaders();
		headers.set("sec1-api-key", apiKey);

		HttpEntity<?> entity = new HttpEntity<>(headers);

		RestTemplate restTemplate = new RestTemplate();

		try {
			ResponseEntity<String> manifestResponseEntity = restTemplate.exchange(apiUrl, HttpMethod.GET, entity,
					String.class);
			JSONObject responseJson = new JSONObject(manifestResponseEntity.getBody());
			return parseJsonToDataList(responseJson);
		} catch (HttpClientErrorException e) {
			logError(e.getResponseBodyAsString());
			throw new RunBuildException("Check your API Key. Failing the build.");
		} catch (Exception ex) {
			logError("" + ex);
			throw new RunBuildException("Error while scanning the application. Failing the build.");
		}
	}

	private List<String> parseJsonToDataList(JSONObject jsonObject) {
		List<String> dataList = new ArrayList<>();
		if (jsonObject.has("data")) {
			JSONArray dataArray = jsonObject.getJSONArray("data");
			for (int i = 0; i < dataArray.length(); i++) {
				dataList.add(dataArray.getString(i));
			}
		}
		return dataList;
	}
}
