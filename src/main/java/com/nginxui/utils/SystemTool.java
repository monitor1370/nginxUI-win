package com.nginxui.utils;

import cn.hutool.system.SystemUtil;

public class SystemTool {

	public static String getSystem() {

		if (SystemUtil.get(SystemUtil.OS_NAME).toLowerCase().contains("windows")) {
			return "Windows";
		} else if (SystemUtil.get(SystemUtil.OS_NAME).toLowerCase().contains("mac os")) {
			return "Mac OS";
		} else {
			return "Linux";
		}

	}

	public static Boolean isWindows() {
		return getSystem().equals("Windows");
	}

	public static Boolean isMacOS() {
		return getSystem().equals("Mac OS");
	}

	public static Boolean isLinux() {
		return getSystem().equals("Linux");
	}

	public static boolean hasRoot() {
		if (SystemTool.isLinux()) {
			String user = System.getProperties().getProperty(SystemUtil.USER_NAME);
			if ("root".equals(user)) {
				return true;
			} else {
				return false;
			}
		}
		return true;
	}

	/**
	 * 当前进程是否以管理员(提升)权限运行.
	 * 仅 Windows 需要判断, 其它平台直接返回 true.
	 */
	public static boolean isElevated() {
		if (!isWindows()) {
			return true;
		}
		try {
			return WinShell32.INSTANCE.IsUserAnAdmin() != 0;
		} catch (Throwable e) {
			// 拿不到时按"未提权"处理, 提示用户以管理员身份重试更安全
			return false;
		}
	}

	/** shell32 仅需的一个 API: 判断当前用户是否属于管理员组且已提权 */
	private interface WinShell32 extends com.sun.jna.Library {
		WinShell32 INSTANCE = com.sun.jna.Native.load("shell32", WinShell32.class);

		int IsUserAnAdmin();
	}

}
