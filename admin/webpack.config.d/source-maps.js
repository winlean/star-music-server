// Kotlin/Wasm 用到了 import.meta，开发版不能把模块包装在 eval() 中。
if (config.mode === "development") {
    const { EvalSourceMapDevToolPlugin } = require("webpack");
    config.plugins = config.plugins.filter(plugin => !(plugin instanceof EvalSourceMapDevToolPlugin));
    config.devtool = "source-map";
}
