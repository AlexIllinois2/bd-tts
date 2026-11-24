{
  description = "bd-tts development shell (Android SDK via ../flakes/sdks/android)";

  inputs = {
    # 安卓 SDK/NDK/JDK/Gradle 全套环境复用 sibling flake，不在本项目重复定义。
    # 该 devshell 提供 JDK 21、Android SDK（platform 34/35、build-tools、NDK 29、
    # cmake 3.22.1、platform-tools）、clang、pkg-config 及全部 ANDROID_* 环境变量。
    # 用绝对路径：flake 的 path: 相对输入是按 store 副本解析，写 ../ 会指到不存在的
    # /nix/store/flakes/...，必须用本机实际位置。
    android.url = "path:/home/v/.local/proj/flakes/sdks/android";
    # 与安卓 devshell 共用同一份 nixpkgs pin，避免两套包版本。
    nixpkgs.follows = "android/nixpkgs";
  };

  outputs = { self, android, nixpkgs }:
    let
      system = "x86_64-linux";
      pkgs = import nixpkgs {
        inherit system;
        config = {
          allowUnfree = true;
          android_sdk.accept_license = true;
        };
      };
      # 该 flake 的 `default` 是桌面 shell（无 Android SDK/JDK）；`android` 才带全套安卓工具链。
      androidShell = android.devShells.${system}.android;
    in {
      # 直接在安卓 devshell 上追加包：overrideAttrs 保留它原有的 env / shellHook /
      # buildInputs（ANDROID_HOME、NDK 软链、aapt2 Maven 绕过等关键设置都不丢）。
      devShells.${system}.default = androidShell.overrideAttrs (old: {
        buildInputs = (old.buildInputs or []) ++ [
          # Chaquopy 17.2 的 buildPython：app/build.gradle 钉 version = "3.14"，
          # 构建机须有 python3.14 + pip（Gradle 构建时联网拉 pypinyin 的 wheel）。
          pkgs.python314
          pkgs.python314Packages.pip
        ];
      });
    };
}
