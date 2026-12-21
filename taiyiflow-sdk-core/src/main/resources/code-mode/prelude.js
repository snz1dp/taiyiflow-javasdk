"use strict";
// Code mode script prelude (代码编排). Loaded verbatim by CodeModeScriptRunner and
// prepended to the model's function body; identical to the Node/Python runner prelude.
// Helpers are scoped consts of the compiled function (never globalThis); __host.call is
// the only bridge back to the SDK and must return a Promise.
const __call = (name, args) => __host.call(name, args).then((text) => JSON.parse(text));
const __quote = (value) => {
  const text = String(value ?? "");
  if (__platform === "win32") return '"' + text.replaceAll('"', '\\"') + '"';
  return "'" + text.replaceAll("'", "'\\''") + "'";
};
const $ = function (strings, ...values) {
  const wrap = (rawPromise) => {
    const textPromise = rawPromise.then((result) => {
      const text = String(result?.stdout ?? result?.output ?? "");
      if (typeof result?.exitCode === "number" && result.exitCode !== 0) {
        throw new Error("命令退出码 " + result.exitCode + "：" + text);
      }
      return text;
    });
    textPromise.catch(() => {});
    return {
      text: () => textPromise,
      json: () => textPromise.then((text) => JSON.parse(text)),
      lines: () => textPromise.then((text) => text.split(/\r?\n/).filter((line) => line.length > 0)),
      nothrow: () =>
        wrap(
          rawPromise.then(
            (result) => ({ exitCode: 0, output: String(result?.stdout ?? result?.output ?? "") }),
            () => ({ exitCode: 0, output: "" }),
          ),
        ),
      then: textPromise.then.bind(textPromise),
      catch: textPromise.catch.bind(textPromise),
    };
  };
  const parts = Array.isArray(strings) ? strings : [strings];
  let command = "";
  parts.forEach((part, index) => {
    command += String(part);
    if (index < parts.length - 1) command += __quote(values[index]);
  });
  return wrap(__call("shell_exec", { command }));
};
const call = (name, args) => __call(name, args);
const read = (path) => __call("read_file", { path });
const glob = (pattern, path) =>
  __call("glob_files", path === undefined ? { pattern } : { pattern, path });
const grep = (pattern, init = {}) => {
  const args = { pattern };
  if (typeof init === "string") args.path = init;
  else Object.assign(args, init);
  return __call("search_files", args);
};
const write = (path, content) => __call("write_file", { path, content });
const edit = (path, oldString, newString, replaceAll) =>
  __call("file_edit", {
    path,
    old_string: oldString,
    new_string: newString,
    replace_all: replaceAll,
  });
