package com.nginxui.utils;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import cn.hutool.core.util.StrUtil;

/**
 * 非标准安装实例 → 新标准实例 的配置迁移(只读源实例, 绝不修改其任何文件).
 *
 * 迁移范围:
 *  1. nginx.conf 主配置;
 *  2. nginx.conf 中 include 引用的子配置(支持通配符, 递归处理子配置里的 include);
 *  3. 配置中 ssl_certificate / ssl_certificate_key 等指令显式指定的证书与私钥.
 *
 * 处理规则:
 *  - 所有文件按"相对源 prefix 的目录结构"复制到新实例, 保证 include 的相对路径可用;
 *  - 源 prefix 内被绝对路径引用的文件, 复制后在新实例配置副本中改写为新 prefix 路径;
 *  - 源 prefix 之外的绝对路径保持原样, 记为外部路径(不复制, 仅提示);
 *  - 迁移完成后逐文件 SHA-256 比对, 并复查 include / 证书路径是否可解析, 保证新实例可加载.
 */
public class NginxConfigMigration {

	private static final Pattern RE_INCLUDE = Pattern.compile("(?m)^[ \\t]*include\\s+([^;\\r\\n]+);");
	private static final Pattern RE_CERT = Pattern.compile(
			"(?m)^[ \\t]*(ssl_certificate|ssl_certificate_key|ssl_trusted_certificate|ssl_client_certificate"
					+ "|ssl_dhparam|ssl_crl|ssl_stapling_file|ssl_password_file)\\s+([^;\\r\\n]+);");

	/** 迁移结果: 含复制/改写/外部/告警/错误清单, 供日志与审计输出 */
	public static class Result {
		public boolean ok = true;
		/** 已复制的文件(源 → 目标) */
		public final List<String> copied = new ArrayList<String>();
		/** 已改写的路径(旧 → 新) */
		public final List<String> rewritten = new ArrayList<String>();
		/** 源 prefix 之外的绝对路径引用(未复制, 保持原样) */
		public final List<String> external = new ArrayList<String>();
		public final List<String> warnings = new ArrayList<String>();
		public final List<String> errors = new ArrayList<String>();
		/** 处理的配置文件数量(含 include 子配置) */
		public int configCount;
		/** 复制的证书/私钥数量 */
		public int certCount;

		public String summary() {
			return "配置文件 " + configCount + " 个，证书/私钥 " + certCount + " 个，"
					+ "路径改写 " + rewritten.size() + " 处，外部路径 " + external.size() + " 处";
		}
	}

	/**
	 * 执行迁移.
	 *
	 * @param srcPrefix 原实例 prefix(nginx 工作目录)
	 * @param srcConf   原实例主配置 nginx.conf
	 * @param dstPrefix 新实例 prefix
	 * @param dstConf   新实例主配置路径(会被覆盖)
	 */
	public static Result migrate(File srcPrefix, File srcConf, File dstPrefix, File dstConf) {
		Result r = new Result();
		if (srcPrefix == null || !srcPrefix.isDirectory()) {
			r.ok = false;
			r.errors.add("原实例目录不存在或不可读: " + (srcPrefix == null ? "(空)" : srcPrefix.getAbsolutePath()));
			return r;
		}
		if (srcConf == null || !srcConf.isFile()) {
			r.ok = false;
			r.errors.add("原实例主配置不存在: " + (srcConf == null ? "(空)" : srcConf.getAbsolutePath()));
			return r;
		}
		if (dstPrefix == null || dstConf == null) {
			r.ok = false;
			r.errors.add("新实例目录未就绪");
			return r;
		}

		Ctx ctx = new Ctx(r, canon(srcPrefix), canon(dstPrefix));
		try {
			processConfig(srcConf, dstConf, ctx, 0);
		} catch (Exception e) {
			r.errors.add("迁移配置失败: " + e.getMessage());
		}
		if (ctx.r.configCount == 0) {
			r.errors.add("未迁移任何配置文件");
		}
		verifyCopiedFiles(ctx, r);
		verifyReferences(ctx, r);
		r.ok = r.errors.isEmpty();
		return r;
	}

	// ==================== 内部实现 ====================

	private static final class Ctx {
		final Result r;
		/** 源 prefix, 正斜杠 + 小写, 用于比较 */
		final String srcFwd;
		/** 源 prefix 原样(正斜杠), 用于改写 */
		final String srcDisplay;
		/** 目标 prefix(正斜杠) */
		final String dstFwd;
		/** 已处理的源配置(规范化路径) */
		final Set<String> processedConfigs = new LinkedHashSet<String>();
		/** 已复制的二进制文件: 源key → 目标路径 */
		final Map<String, File> binaryCopies = new LinkedHashMap<String, File>();
		/** 写出的目标配置(用于最终引用复查) */
		final List<File> writtenConfigs = new ArrayList<File>();

		Ctx(Result r, String srcCanon, String dstCanon) {
			this.r = r;
			this.srcDisplay = srcCanon.replace('\\', '/');
			this.srcFwd = srcDisplay.toLowerCase(Locale.ROOT);
			this.dstFwd = dstCanon.replace('\\', '/');
		}
	}

	/** 递归处理一个配置文件: 复制 include/证书 → 改写路径 → 写入目标 */
	private static void processConfig(File src, File dst, Ctx ctx, int depth) {
		if (depth > 20) {
			ctx.r.warnings.add("include 嵌套超过 20 层, 已停止递归: " + src.getAbsolutePath());
			return;
		}
		String key = canon(src).toLowerCase(Locale.ROOT);
		if (!ctx.processedConfigs.add(key)) {
			return;
		}
		byte[] bytes;
		try {
			bytes = Files.readAllBytes(src.toPath());
		} catch (Exception e) {
			ctx.r.errors.add("读取配置失败: " + src.getAbsolutePath() + " - " + e.getMessage());
			return;
		}
		Decoded text = decode(bytes);

		// 1) include: 递归复制子配置
		Matcher im = RE_INCLUDE.matcher(text.text);
		while (im.find()) {
			String raw = cleanPath(im.group(1));
			if (StrUtil.isEmpty(raw)) {
				continue;
			}
			File resolved = resolveInclude(raw, src, ctx);
			List<File> matched = expand(resolved);
			if (matched.isEmpty()) {
				ctx.r.warnings.add("include 未匹配到文件: " + raw + " (解析为 " + resolved.getAbsolutePath() + ")");
				continue;
			}
			for (File f : matched) {
				if (isUnder(f, ctx)) {
					File target = new File(ctx.dstFwd, relativize(f, ctx));
					processConfig(f, target, ctx, depth + 1);
				} else {
					ctx.r.external.add("include 外部文件(未复制): " + f.getAbsolutePath());
				}
			}
		}

		// 2) 证书/私钥: 复制到新实例并保留相对结构
		Matcher cm = RE_CERT.matcher(text.text);
		while (cm.find()) {
			String raw = cleanPath(cm.group(2));
			if (StrUtil.isEmpty(raw)) {
				continue;
			}
			File resolved = resolveCert(raw, src, ctx);
			if (!resolved.isFile()) {
				ctx.r.errors.add("证书/私钥文件不存在: " + resolved.getAbsolutePath() + " (指令 " + cm.group(1) + ")");
				continue;
			}
			if (isUnder(resolved, ctx)) {
				copyBinary(resolved, ctx);
			} else {
				ctx.r.external.add("证书/私钥外部路径(未复制, 保持原样): " + resolved.getAbsolutePath());
			}
		}

		// 3) 改写指向源 prefix 的绝对路径
		String rewrittenText = rewritePrefix(text.text, ctx);
		File parent = dst.getParentFile();
		if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
			ctx.r.errors.add("创建目标目录失败: " + parent.getAbsolutePath());
			return;
		}
		try {
			Files.write(dst.toPath(), rewrittenText.getBytes(text.charset));
		} catch (Exception e) {
			ctx.r.errors.add("写入目标配置失败: " + dst.getAbsolutePath() + " - " + e.getMessage());
			return;
		}
		ctx.r.configCount++;
		ctx.r.copied.add(src.getAbsolutePath() + " -> " + dst.getAbsolutePath());
		ctx.writtenConfigs.add(dst);
	}

	/** 复制二进制文件(证书/私钥), 保留相对源 prefix 的目录结构 */
	private static void copyBinary(File src, Ctx ctx) {
		String key = canon(src).toLowerCase(Locale.ROOT);
		if (ctx.binaryCopies.containsKey(key)) {
			return;
		}
		File dst = new File(ctx.dstFwd, relativize(src, ctx));
		File parent = dst.getParentFile();
		if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
			ctx.r.errors.add("创建目录失败: " + parent.getAbsolutePath());
			return;
		}
		try {
			Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
			ctx.binaryCopies.put(key, dst);
			ctx.r.certCount++;
			ctx.r.copied.add(src.getAbsolutePath() + " -> " + dst.getAbsolutePath());
		} catch (Exception e) {
			ctx.r.errors.add("复制文件失败: " + src.getAbsolutePath() + " -> " + dst.getAbsolutePath()
					+ " - " + e.getMessage());
		}
	}

	/** 逐文件 SHA-256 比对: 保证复制完整、无损坏 */
	private static void verifyCopiedFiles(Ctx ctx, Result r) {
		for (Map.Entry<String, File> e : ctx.binaryCopies.entrySet()) {
			File src = new File(e.getKey());
			File dst = e.getValue();
			if (!dst.isFile()) {
				r.errors.add("校验失败: 目标文件不存在 " + dst.getAbsolutePath());
				continue;
			}
			try {
				if (!sha256(src).equals(sha256(dst))) {
					r.errors.add("校验失败: 文件内容不一致 " + src.getAbsolutePath() + " -> " + dst.getAbsolutePath());
				}
			} catch (Exception ex) {
				r.errors.add("校验失败: " + dst.getAbsolutePath() + " - " + ex.getMessage());
			}
		}
		// 配置文件: 目标必须存在且非空
		for (int i = 0; i < ctx.r.copied.size(); i++) {
			String line = ctx.r.copied.get(i);
			int idx = line.indexOf(" -> ");
			if (idx < 0) {
				continue;
			}
			File dst = new File(line.substring(idx + 4));
			if (!dst.isFile() || dst.length() == 0) {
				r.errors.add("校验失败: 目标配置缺失或为空 " + dst.getAbsolutePath());
			}
		}
	}

	/** 复查新配置中的 include / 证书路径能否解析, 避免启动时缺文件 */
	private static void verifyReferences(Ctx ctx, Result r) {
		for (File conf : ctx.writtenConfigs) {
			String text;
			try {
				text = decode(Files.readAllBytes(conf.toPath())).text;
			} catch (Exception e) {
				r.errors.add("复验配置失败: " + conf.getAbsolutePath() + " - " + e.getMessage());
				continue;
			}
			Matcher im = RE_INCLUDE.matcher(text);
			while (im.find()) {
				String raw = cleanPath(im.group(1));
				if (StrUtil.isEmpty(raw)) {
					continue;
				}
				File resolved = resolveNewInclude(raw, conf, ctx);
				List<File> matched = expand(resolved);
				if (matched.isEmpty()) {
					r.errors.add("复验失败: 新配置 include 无法解析 -> " + raw + " (" + conf.getName() + ")");
				}
			}
			Matcher cm = RE_CERT.matcher(text);
			while (cm.find()) {
				String raw = cleanPath(cm.group(2));
				if (StrUtil.isEmpty(raw)) {
					continue;
				}
				File resolved = resolveNewCert(raw, conf, ctx);
				if (!resolved.isFile()) {
					r.errors.add("复验失败: 新配置引用的文件不存在 -> " + resolved.getAbsolutePath()
							+ " (" + cm.group(1) + " @ " + conf.getName() + ")");
				}
			}
		}
	}

	/** 改写文本中指向源 prefix 的绝对路径(兼容 / 与 \ 两种写法, 忽略大小写) */
	private static String rewritePrefix(String text, Ctx ctx) {
		String out = text;
		String[] variants = new String[] { ctx.srcDisplay, ctx.srcDisplay.replace('/', '\\') };
		for (String v : variants) {
			if (StrUtil.isEmpty(v)) {
				continue;
			}
			Pattern p = Pattern.compile(Pattern.quote(v) + "(?=[\\\\/\\s\"';]|$)", Pattern.CASE_INSENSITIVE);
			Matcher m = p.matcher(out);
			StringBuffer sb = new StringBuffer();
			boolean found = false;
			while (m.find()) {
				if (!found) {
					found = true;
					ctx.r.rewritten.add(ctx.srcDisplay + " -> " + ctx.dstFwd);
				}
				m.appendReplacement(sb, Matcher.quoteReplacement(ctx.dstFwd));
			}
			if (found) {
				m.appendTail(sb);
				out = sb.toString();
			}
		}
		return out;
	}

	/**
	 * include 的路径解析: nginx 对 include 以"当前配置文件所在目录"为基准,
	 * 同时兼容"以 prefix 为基准"的写法: 先按配置文件目录找, 找不到再按 prefix 找.
	 */
	private static File resolveInclude(String raw, File confFile, Ctx ctx) {
		File f = new File(raw);
		if (f.isAbsolute()) {
			return f;
		}
		File sibling = new File(confFile.getParentFile(), raw);
		if (!expand(sibling).isEmpty()) {
			return sibling;
		}
		return new File(ctx.srcDisplay, raw);
	}

	/**
	 * 证书/私钥的路径解析: ssl_* 指令的相对路径以 prefix 为基准,
	 * 找不到时再回退到配置文件所在目录(兼容手工部署习惯).
	 */
	private static File resolveCert(String raw, File confFile, Ctx ctx) {
		File f = new File(raw);
		if (f.isAbsolute()) {
			return f;
		}
		File byPrefix = new File(ctx.srcDisplay, raw);
		if (byPrefix.isFile()) {
			return byPrefix;
		}
		File byConf = new File(confFile.getParentFile(), raw);
		return byConf.isFile() ? byConf : byPrefix;
	}

	/** 复验: include 以新配置文件目录为基准, 找不到再回退到新 prefix */
	private static File resolveNewInclude(String raw, File confFile, Ctx ctx) {
		File f = new File(raw);
		if (f.isAbsolute()) {
			return f;
		}
		File sibling = new File(confFile.getParentFile(), raw);
		return expand(sibling).isEmpty() ? new File(ctx.dstFwd, raw) : sibling;
	}

	/** 复验: 证书/私钥以新 prefix 为基准, 找不到再回退到配置文件目录 */
	private static File resolveNewCert(String raw, File confFile, Ctx ctx) {
		File f = new File(raw);
		if (f.isAbsolute()) {
			return f;
		}
		File byPrefix = new File(ctx.dstFwd, raw);
		if (byPrefix.isFile()) {
			return byPrefix;
		}
		File byConf = new File(confFile.getParentFile(), raw);
		return byConf.isFile() ? byConf : byPrefix;
	}

	/** 通配符展开(如 conf.d/*.conf); 无通配符时返回存在即单元素 */
	private static List<File> expand(File patternFile) {
		List<File> out = new ArrayList<File>();
		String name = patternFile.getName();
		if (!name.contains("*") && !name.contains("?")) {
			if (patternFile.isFile()) {
				out.add(patternFile);
			}
			return out;
		}
		File dir = patternFile.getParentFile();
		if (dir == null || !dir.isDirectory()) {
			return out;
		}
		File[] children = dir.listFiles();
		if (children == null) {
			return out;
		}
		try {
			PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + name);
			for (File c : children) {
				if (c.isFile() && matcher.matches(Paths.get(c.getName()))) {
					out.add(c);
				}
			}
		} catch (Exception e) {
			// 非法 glob: 退化为存在性判断
			if (patternFile.isFile()) {
				out.add(patternFile);
			}
		}
		return out;
	}

	private static boolean isUnder(File f, Ctx ctx) {
		String p = canon(f).replace('\\', '/').toLowerCase(Locale.ROOT);
		return p.equals(ctx.srcFwd) || p.startsWith(ctx.srcFwd + "/");
	}

	private static String relativize(File f, Ctx ctx) {
		String p = canon(f).replace('\\', '/');
		String base = ctx.srcDisplay.endsWith("/") ? ctx.srcDisplay : ctx.srcDisplay + "/";
		if (p.length() > base.length() && p.toLowerCase(Locale.ROOT).startsWith(base.toLowerCase(Locale.ROOT))) {
			return p.substring(base.length());
		}
		return f.getName();
	}

	private static String canon(File f) {
		try {
			return f.getCanonicalPath();
		} catch (Exception e) {
			return f.getAbsolutePath();
		}
	}

	/** 去掉引号与首尾空白; 去掉行内注释 */
	private static String cleanPath(String raw) {
		String s = StrUtil.trim(raw);
		if (s == null) {
			return "";
		}
		if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
			s = s.substring(1, s.length() - 1);
		}
		int hash = s.indexOf(" #");
		if (hash > 0) {
			s = s.substring(0, hash);
		}
		return s.trim();
	}

	private static String sha256(File f) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		byte[] buf = Files.readAllBytes(f.toPath());
		byte[] digest = md.digest(buf);
		StringBuilder sb = new StringBuilder();
		for (byte b : digest) {
			sb.append(String.format("%02x", b));
		}
		return sb.toString();
	}

	private static final class Decoded {
		final String text;
		final Charset charset;

		Decoded(String text, Charset charset) {
			this.text = text;
			this.charset = charset;
		}
	}

	/** 优先 UTF-8, 失败回退 GBK, 最后按 Latin-1 兜底; 原样按同编码写回 */
	private static Decoded decode(byte[] bytes) {
		Decoded d = tryDecode(bytes, StandardCharsets.UTF_8);
		if (d != null) {
			return d;
		}
		if (Charset.isSupported("GBK")) {
			d = tryDecode(bytes, Charset.forName("GBK"));
			if (d != null) {
				return d;
			}
		}
		return new Decoded(new String(bytes, StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1);
	}

	private static Decoded tryDecode(byte[] bytes, Charset cs) {
		try {
			CharsetDecoder decoder = cs.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT);
			return new Decoded(decoder.decode(ByteBuffer.wrap(bytes)).toString(), cs);
		} catch (CharacterCodingException e) {
			return null;
		}
	}
}
