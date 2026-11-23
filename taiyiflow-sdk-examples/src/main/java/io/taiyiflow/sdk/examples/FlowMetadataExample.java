package io.taiyiflow.sdk.examples;

import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.transport.envelope.FlowMetadata;

public final class FlowMetadataExample {
    public static void main(String[] args) throws Exception {
        TaiyiAgent agent = createAgent(env("TAIYIFLOW_BASE_URL"), env("TAIYIFLOW_API_KEY"),
                System.getenv("TAIYIFLOW_FLOW_ID"));
        try {
            FlowMetadata metadata = agent.getFlowMetadata();
            System.out.println("Flow: " + metadata.getName() + " (" + metadata.getId() + ")");
            System.out.println("Owner: " + metadata.getOwnerAppId());
            System.out.println("Features: " + metadata.getFeatures());
            System.out.println("Knowledges: " + metadata.getKnowledges().stream().map(FlowMetadata.Knowledge::name).toList());
        } finally {
            agent.shutdown();
        }
    }

    static TaiyiAgent createAgent(String baseUrl, String apiKey, String flowId) {
        return TaiyiAgent.builder().baseUrl(baseUrl).apiKey(apiKey).flowId(flowId).build();
    }

    static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing environment variable: " + name);
        return value;
    }
}
