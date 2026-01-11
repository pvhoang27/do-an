@echo off
echo ================================
echo Building Case Service Docker Image
echo ================================
echo.

cd case-service

echo Building image...
docker build -t case-service:latest .

if %errorlevel% equ 0 (
    echo.
    echo ✅ Build successful!
    echo.
    echo 📊 Image info:
    docker images | findstr case-service
    echo.
    echo 🚀 To run the service:
    echo    docker-compose up case-service
) else (
    echo.
    echo ❌ Build failed!
    exit /b 1
)
