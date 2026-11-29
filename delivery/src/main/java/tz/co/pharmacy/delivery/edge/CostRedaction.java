package tz.co.pharmacy.delivery.edge;

import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tz.co.pharmacy.delivery.api.ApiResponse;
import tz.co.pharmacy.delivery.api.CostFields;

/**
 * Leaves cost out of every answer for a caller without {@value CostFields#PERMISSION} (QA-AUTH-5):
 * products' cost prices, batches' unit costs, stock value at cost, the dashboard's purchases and
 * gross profit. One place for every endpoint, so a new view with a cost field is covered by its
 * name ({@link CostFields#NAMES}). It runs last, after the entity tag and location are set.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
class CostRedaction implements ResponseBodyAdvice<Object> {

  private final JsonMapper json;

  CostRedaction(JsonMapper json) {
    this.json = json;
  }

  @Override
  public boolean supports(
      MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
    return true;
  }

  @Override
  public Object beforeBodyWrite(
      Object body,
      MethodParameter returnType,
      MediaType selectedContentType,
      Class<? extends HttpMessageConverter<?>> selectedConverterType,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (!(body instanceof ApiResponse<?> answer) || answer.data() == null || CostFields.visible()) {
      return body;
    }
    JsonNode tree = json.valueToTree(body);
    strip(tree);
    return tree;
  }

  private static void strip(JsonNode node) {
    if (node instanceof ObjectNode object) {
      object.remove(CostFields.NAMES);
    }
    if (node != null && node.isContainer()) {
      for (JsonNode child : node.values()) {
        strip(child);
      }
    }
  }
}
