package io.github.ly1806620741.arthas.plugin;

import com.taobao.arthas.core.command.model.EchoModel;
import com.taobao.arthas.core.shell.command.AnnotatedCommand;
import com.taobao.arthas.core.shell.command.CommandProcess;
import com.taobao.middleware.cli.annotations.Description;
import com.taobao.middleware.cli.annotations.Name;
import com.taobao.middleware.cli.annotations.Option;
import com.taobao.middleware.cli.annotations.Summary;

/**
 * {@code v-trace}：mock 的 trace 变量插件命令。
 *
 * <p>它负责给 {@code mock} 的表达式注入 {@code #trace} 变量：自动识别当前 JVM 里的
 * MDC（logback/log4j2）、OpenTelemetry、SkyWalking 等组件，取当前线程的 traceId。</p>
 */
@Name("v-trace")
@Summary("mock 扩展变量插件：把当前线程的 traceId 注入 #trace，供 --when / -b / -a 使用")
@Description("v-trace 命令使用示例：\n" +
        "  1. 查看变量与当前 traceId: v-trace\n" +
        "  2. 探测可用的 trace 组件: v-trace --detect\n" +
        "  3. 指定 MDC key: v-trace --mdc-key tid\n" +
        "  4. 临时写死 traceId（本地验证）: v-trace --override aaaa-1\n" +
        "  5. 关闭/开启解析: v-trace --disable / v-trace --enable\n" +
        "  6. 清除写死的 traceId: v-trace --clear-override\n")
public class VTraceCommand extends AnnotatedCommand {

    private boolean detect = false;
    private String mdcKey;
    private String overrideTraceId;
    private boolean clearOverride = false;
    private boolean enable = false;
    private boolean disable = false;

    @Option(longName = "detect", flag = true)
    @Description("Detect trace components (MDC / OpenTelemetry / SkyWalking) and show the resolved traceId")
    public void setDetect(boolean detect) {
        this.detect = detect;
    }

    @Option(longName = "mdc-key")
    @Description("Preferred MDC key used to read traceId, e.g. traceId / tid / X-B3-TraceId")
    public void setMdcKey(String mdcKey) {
        this.mdcKey = mdcKey;
    }

    @Option(longName = "override")
    @Description("Force the #trace value on the current thread, useful for local verification")
    public void setOverrideTraceId(String overrideTraceId) {
        this.overrideTraceId = overrideTraceId;
    }

    @Option(longName = "clear-override", flag = true)
    @Description("Clear the forced #trace value")
    public void setClearOverride(boolean clearOverride) {
        this.clearOverride = clearOverride;
    }

    @Option(longName = "enable", flag = true)
    @Description("Enable #trace resolution")
    public void setEnable(boolean enable) {
        this.enable = enable;
    }

    @Option(longName = "disable", flag = true)
    @Description("Disable #trace resolution")
    public void setDisable(boolean disable) {
        this.disable = disable;
    }

    public boolean isDetect() {
        return detect;
    }

    public String getMdcKey() {
        return mdcKey;
    }

    public String getOverrideTraceId() {
        return overrideTraceId;
    }

    public boolean isClearOverride() {
        return clearOverride;
    }

    public boolean isEnable() {
        return enable;
    }

    public boolean isDisable() {
        return disable;
    }

    @Override
    public void process(CommandProcess process) {        if (enable && disable) {
            process.end(-1, "--enable and --disable cannot be used together.");
            return;
        }
        if (enable) {
            TraceVariableResolver.setEnabled(true);
        }
        if (disable) {
            TraceVariableResolver.setEnabled(false);
        }
        if (mdcKey != null && !mdcKey.trim().isEmpty()) {
            TraceVariableResolver.setPreferredMdcKey(mdcKey);
        }
        if (clearOverride) {
            TraceVariableResolver.clearOverride();
        }
        if (overrideTraceId != null && !overrideTraceId.trim().isEmpty()) {
            TraceVariableResolver.setOverride(overrideTraceId);
        }

        StringBuilder output = new StringBuilder();
        for (String line : TraceVariableResolver.describeVariable()) {
            output.append(line).append('\n');
        }
        if (detect) {
            output.append('\n');
            for (String line : TraceVariableResolver.detect()) {
                output.append(line).append('\n');
            }
        }
        EchoModel echoModel = new EchoModel();
        echoModel.setContent(output.toString());
        process.appendResult(echoModel);
        process.end(0, "OK");
    }
}
