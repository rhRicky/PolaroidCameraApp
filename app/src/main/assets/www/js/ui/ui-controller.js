/**
 * Polaroid Camera - UI controller module
 *
 * Photos are taken by the device's own camera app. "Use Camera" calls the
 * native AndroidBridge.openSystemCamera(), and once the system camera returns
 * MainActivity hands the JPEG back through window.onSystemCameraPhoto().
 * There is no in-app camera preview and no getUserMedia anywhere in this app.
 */

const UIController = (function() {

    function init() {
        const cameraBtn = document.getElementById('cameraBtn');

        if (!cameraBtn) {
            console.error("Camera button not found");
            return;
        }

        cameraBtn.addEventListener('click', function() {
            if (window.AndroidBridge && window.AndroidBridge.openSystemCamera) {
                // Hand photo taking to the system camera app
                window.AndroidBridge.openSystemCamera();
            } else {
                // Running in a browser: fall back to the file picker so the
                // button still does something useful during development.
                const input = document.getElementById('imageUpload');
                if (input) input.click();
            }
        });
    }

    // Public API
    return {
        init: init
    };
})();
