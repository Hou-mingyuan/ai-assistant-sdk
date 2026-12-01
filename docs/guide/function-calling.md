# Function Calling

Function Calling 让模型可以发现并调用服务端注册的工具。适合查询业务系统、触发轻量动作或访问受控数据源。

## 注册工具

实现 `ToolDefinition` 并注册为 Spring Bean：

```java
import com.aiassistant.tool.ToolDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

@Component
public class WeatherTool implements ToolDefinition {
    @Override
    public String name() {
        return "get_weather";
    }

    @Override
    public String description() {
        return "查询指定城市的天气";
    }

    @Override
    public JsonNode parametersSchema() {
        ObjectNode schema = new ObjectMapper().createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("city").put("type", "string");
        schema.putArray("required").add("city");
        return schema;
    }

    @Override
    public String execute(JsonNode arguments) {
        return "示例天气：" + arguments.path("city").asText() + "，晴";
    }
}
```

启动后，工具会进入工具注册表，模型在需要时可以触发调用。

## 使用建议

- 工具名称保持稳定，避免频繁改名。
- 参数 schema 要尽量明确，减少模型误调用。
- 工具内部必须做权限和参数校验，不要只依赖模型输入。
- 对外部系统调用设置超时、重试和熔断。
- 对有副作用的工具增加审计日志。
