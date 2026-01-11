#!/bin/bash

echo "🐳 Building Case Service Docker Image..."
echo "=========================================="

cd case-service

# Build Docker image
echo "📦 Building image..."
docker build -t case-service:latest .

if [ $? -eq 0 ]; then
    echo "✅ Build successful!"
    echo ""
    echo "📊 Image info:"
    docker images | grep case-service
    echo ""
    echo "🚀 To run the service:"
    echo "   docker-compose up case-service"
else
    echo "❌ Build failed!"
    exit 1
fi
