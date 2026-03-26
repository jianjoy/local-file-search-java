@REM ----------------------------------------------------------------------------
@REM Licensed to the Apache Software Foundation (ASF) under one
@REM or more contributor license agreements.  See the NOTICE file
@REM distributed with this work for additional information
@REM regarding copyright ownership.  The ASF licenses this file
@REM to you under the Apache License, Version 2.0 (the
@REM "License"); you may not use this file except in compliance
@REM with the License.  You may obtain a copy of the License at
@REM
@REM    https://www.apache.org/licenses/LICENSE-2.0
@REM
@REM Unless required by applicable law or agreed to in writing,
@REM software distributed under the License is distributed on an
@REM "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
@REM KIND, either express or implied.  See the License for the
@REM specific language governing permissions and limitations
@REM under the License.
@REM ----------------------------------------------------------------------------

@REM ----------------------------------------------------------------------------
@REM Apache Maven Wrapper startup batch script, version 3.3.2
@REM ----------------------------------------------------------------------------

@IF "%__MVNW_ARG0_NAME__%"=="" (SET "__MVNW_ARG0_NAME__=%~nx0")
@SET __ = 
@SET "__MVN_CMD__="
@SET "__MVN_CMD_JAR_URL__="
@SET "__MVN_CMD_FOUND__="
@SET "__MVNW_SAVE_ERRORLEVEL__="
@SET "__MVNW_SAVE_LAST_ERRORLEVEL__="

@IF NOT "%MVNW_USERNAME%"=="" (
  @SET "MVNW_USERNAME=%MVNW_USERNAME%"
)
@IF NOT "%MVNW_PASSWORD%"=="" (
  @SET "MVNW_PASSWORD=%MVNW_PASSWORD%"
)

@SET MAVEN_PROJECTBASEDIR=%~dp0
@IF NOT "%MAVEN_BASEDIR%"=="" (
  @SET "MAVEN_PROJECTBASEDIR=%MAVEN_BASEDIR%"
)

@SET MVNW_REPOURL=
@FOR /F "usebackq tokens=1,2 delims==" %%A IN ("%MAVEN_PROJECTBASEDIR%\.mvn\wrapper\maven-wrapper.properties") DO (
  @IF "%%A"=="distributionUrl" SET "MVNW_DIST_URL=%%B"
  @IF "%%A"=="wrapperUrl" SET "MVNW_CMD_JAR_URL=%%B"
)

@SET "MVNW_DIST_FILENAME=%MVNW_DIST_URL%"
@FOR %%I IN ("%MVNW_DIST_URL%") DO (
  @SET "MVNW_DIST_FILENAME=%%~nxI"
)

@SET "MVNW_DIST_NAME=%MVNW_DIST_FILENAME:~0,-4%"
@SET "M2_HOME=%USERPROFILE%\.m2\wrapper\dists\%MVNW_DIST_NAME%"

@IF EXIST "%M2_HOME%\bin\mvn.cmd" (
  @SET "__MVN_CMD__=%M2_HOME%\bin\mvn.cmd"
  @GOTO :mvn_execute
)
@IF EXIST "%M2_HOME%\bin\mvn.bat" (
  @SET "__MVN_CMD__=%M2_HOME%\bin\mvn.bat"
  @GOTO :mvn_execute
)

@ECHO [INFO] Maven Wrapper: Downloading Maven %MVNW_DIST_NAME%...
@ECHO [INFO] Distribution URL: %MVNW_DIST_URL%

@SET "MVNW_TMP=%TEMP%\mvnw-%RANDOM%"
@MKDIR "%MVNW_TMP%" 2>NUL

@SET "MVNW_ZIP=%MVNW_TMP%\%MVNW_DIST_FILENAME%"

@powershell -NoProfile -NonInteractive -Command ^
  "$ProgressPreference='SilentlyContinue'; " ^
  "Invoke-WebRequest -Uri '%MVNW_DIST_URL%' -OutFile '%MVNW_ZIP%'" ^
  || GOTO :mvn_download_failed

@ECHO [INFO] Extracting to %M2_HOME%...
@MKDIR "%M2_HOME%" 2>NUL
@powershell -NoProfile -NonInteractive -Command ^
  "Expand-Archive -Path '%MVNW_ZIP%' -DestinationPath '%USERPROFILE%\.m2\wrapper\dists\' -Force" ^
  || GOTO :mvn_extract_failed

@DEL /Q "%MVNW_ZIP%" 2>NUL
@RMDIR /S /Q "%MVNW_TMP%" 2>NUL

@IF EXIST "%M2_HOME%\bin\mvn.cmd" (
  @SET "__MVN_CMD__=%M2_HOME%\bin\mvn.cmd"
  @GOTO :mvn_execute
)
@IF EXIST "%M2_HOME%\bin\mvn.bat" (
  @SET "__MVN_CMD__=%M2_HOME%\bin\mvn.bat"
  @GOTO :mvn_execute
)

:mvn_download_failed
@ECHO [ERROR] Failed to download Maven. Please check your internet connection.
@EXIT /B 1

:mvn_extract_failed
@ECHO [ERROR] Failed to extract Maven.
@EXIT /B 1

:mvn_execute
@SET "M2_HOME=%M2_HOME%"
@"%__MVN_CMD__%" %*
@EXIT /B %ERRORLEVEL%
