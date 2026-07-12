val scala3Version = "3.6.4"

lazy val root = project
  .in(file("."))
  .settings(
    name         := "bigzonzo",
    version      := "0.1.0",
    scalaVersion := scala3Version,
    libraryDependencies ++= Seq(
      "com.lihaoyi"   %% "ujson"       % "4.1.0",
      "org.scalatest" %% "scalatest"   % "3.2.19" % Test,
      "com.lihaoyi"   %% "requests"    % "0.9.0"  % Test
    ),
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Yretain-trees"   // needed for macro annotations in tests
    )
  )
