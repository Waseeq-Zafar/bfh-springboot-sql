package com.waseeq.BFH.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waseeq.BFH.dto.GenerateWebhookRequest;
import com.waseeq.BFH.dto.GenerateWebhookResponse;
import com.waseeq.BFH.entity.Solution;
import com.waseeq.BFH.repository.SolutionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class QualifierFlowServiceImpl implements QualifierFlowService {

    private final RestTemplate restTemplate;
    private final SolutionRepository repository;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${app.name}")
    private String name;

    @Value("${app.regNo}")
    private String regNo;

    @Value("${app.email}")
    private String email;

    @Value("${app.baseUrl}")
    private String baseUrl;

    @Value("${app.generatePath}")
    private String generatePath;

    @Value("${app.defaultAuthPrefix:}")
    private String defaultAuthPrefix;

    @Override
    public void executeOnce() {
        log.info("Starting BFH qualifier flow for regNo={}", regNo);
        String generateUrl = baseUrl + generatePath;

        GenerateWebhookRequest req = new GenerateWebhookRequest(name, regNo, email);

        ResponseEntity<GenerateWebhookResponse> genResp;
        try {
            genResp = restTemplate.postForEntity(generateUrl, req, GenerateWebhookResponse.class);
        } catch (Exception e) {
            log.error("Failed to call generateWebhook: {}", e.getMessage(), e);
            return;
        }

        if (!genResp.getStatusCode().is2xxSuccessful() || genResp.getBody() == null) {
            log.error("generateWebhook returned non-2xx or empty body: {}", genResp);
            return;
        }

        String webhookUrl = genResp.getBody().getWebhook();
        String accessToken = genResp.getBody().getAccessToken();
        log.info("Received webhookUrl={} and accessToken(length)={}", webhookUrl, accessToken == null ? 0 : accessToken.length());

        // Decide Q1 or Q2
        int lastTwo = parseLastTwoDigits(regNo);
        boolean odd = (lastTwo % 2 != 0);
        String questionId = odd ? "Q1" : "Q2";

        // Build final SQL
        String finalQuery = odd ? solveQuestion1() : solveQuestion2();

        // Save to DB before submission
        Solution s = Solution.builder()
                .regNo(regNo)
                .questionId(questionId)
                .finalQuery(finalQuery)
                .webhookUrl(webhookUrl)
                .accessTokenUsed(mask(accessToken))
                .createdAt(Instant.now())
                .build();
        repository.save(s);

        // Submit
        Map<String, String> payload = new HashMap<>();
        payload.put("finalQuery", finalQuery);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String authHeader = (defaultAuthPrefix == null ? "" : defaultAuthPrefix) + (accessToken == null ? "" : accessToken);
        headers.set("Authorization", authHeader);

        try {
            ResponseEntity<String> submitResp = restTemplate.exchange(webhookUrl, HttpMethod.POST, new HttpEntity<>(payload, headers), String.class);
            s.setSubmissionStatus(submitResp.getStatusCode().toString());
            s.setSubmissionResponse(submitResp.getBody());
            repository.save(s);
            log.info("Submission success: {}", s.getSubmissionStatus());
        } catch (HttpClientErrorException.Unauthorized e) {
            if (defaultAuthPrefix == null || defaultAuthPrefix.isBlank()) {
                log.warn("Unauthorized without prefix; retrying with 'Bearer ' prefix");
                headers.set("Authorization", "Bearer " + accessToken);
                ResponseEntity<String> retryResp = restTemplate.exchange(webhookUrl, HttpMethod.POST, new HttpEntity<>(payload, headers), String.class);
                s.setSubmissionStatus(retryResp.getStatusCode().toString());
                s.setSubmissionResponse(retryResp.getBody());
                repository.save(s);
                log.info("Retry submission status: {}", s.getSubmissionStatus());
            } else {
                s.setSubmissionStatus("401");
                s.setSubmissionResponse(e.getResponseBodyAsString());
                repository.save(s);
                log.error("Unauthorized even with prefix set");
            }
        } catch (Exception e) {
            s.setSubmissionStatus("ERROR");
            s.setSubmissionResponse(e.getMessage());
            repository.save(s);
            log.error("Failed to submit finalQuery: {}", e.getMessage(), e);
        }
    }

    private int parseLastTwoDigits(String regNo) {
        if (regNo == null || regNo.isBlank()) return 1;
        Matcher m = Pattern.compile("(\\d{2})\\D*$|(\\d)(\\d)\\D*$").matcher(regNo);
        if (m.find()) {
            String g = null;
            for (int i = 1; i <= m.groupCount(); i++) {
                try {
                    String tmp = m.group(i);
                    if (tmp != null && tmp.matches("\\d+")) g = tmp;
                } catch (Exception ignored) {}
            }
            if (g != null && g.length() == 2) return Integer.parseInt(g);
        }
        String digits = regNo.replaceAll("\\D+", "");
        if (digits.length() >= 2) {
            String last2 = digits.substring(digits.length() - 2);
            return Integer.parseInt(last2);
        }
        return 1;
    }

    private String solveQuestion1() {
        return """
            SELECT 
                p.amount AS SALARY,
                CONCAT(e.first_name, ' ', e.last_name) AS NAME,
                TIMESTAMPDIFF(YEAR, e.dob, CURRENT_DATE) AS AGE,
                d.department_name AS DEPARTMENT_NAME
            FROM payments p
            JOIN employee e ON p.emp_id = e.emp_id
            JOIN department d ON e.department = d.department_id
            WHERE DAY(p.payment_time) <> 1
            ORDER BY p.amount DESC
            LIMIT 1;
        """;
    }

    private String solveQuestion2() {
        return """
            SELECT 
                e1.emp_id,
                e1.first_name,
                e1.last_name,
                d.department_name,
                COUNT(e2.emp_id) AS younger_employees_count
            FROM employee e1
            JOIN department d ON e1.department = d.department_id
            LEFT JOIN employee e2 
                ON e1.department = e2.department
               AND e2.dob > e1.dob
            GROUP BY e1.emp_id, e1.first_name, e1.last_name, d.department_name
            ORDER BY e1.emp_id DESC;
        """;
    }

    private String mask(String token) {
        if (token == null) return null;
        if (token.length() <= 10) return "****";
        return token.substring(0, 4) + "****" + token.substring(token.length() - 4);
    }
}
