/**
 * Polaroid Camera - main entry file
 * Initializes and coordinates all modules
 */

// Initialize the app once the DOM is ready
document.addEventListener('DOMContentLoaded', function() {
    
    // Preload the mobile features module onto a global
    const loadMobileFeatures = async () => {
        try {
            const mobileFeatures = await import('./utils/mobileFeatures.js');
            window.mobileFeatures = mobileFeatures;
            console.log('Mobile features module loaded');
        } catch (error) {
            console.warn('Mobile features module failed to load:', error);
        }
    };
    
    // Preload the Homemade Apple font so the date text renders correctly
    const fontLoader = async () => {
        
        try {
            // Try to load the font
            const font = new FontFace(
                'Homemade Apple', 
                `url(assets/fonts/homemade-0.woff2)`
            );
            
            // Wait for the font to load
            await font.load();
            
            // Add the font to the document
            document.fonts.add(font);
            
        } catch (err) {
            console.warn("Font failed to load, using a fallback font:", err);
        }
    };
    
    // Load the font and mobile features in parallel, then initialize the app
    Promise.all([fontLoader(), loadMobileFeatures()]).then(() => {
        // Initialize the core module
        PolaroidCore.init();
        
        // Initialize UI interactions
        UIController.init();
    });

    // Called by MainActivity when the system camera returns a photo.
    //
    // The photo arrives as a short URL served by the app's own loopback HTTP
    // server, NOT as an inline base64 string: a camera photo is ~0.5-1 MB and
    // pushing that through the JavaScript bridge overruns its size limit, which
    // made the import fail. Fetching it here is same-origin, so the canvas is
    // not tainted and toDataURL() keeps working.
    window.onSystemCameraPhoto = function(photoUrl) {
        if (!photoUrl) return;

        fetch(photoUrl, { cache: 'no-store' })
            .then(function (res) {
                if (!res.ok) throw new Error('HTTP ' + res.status);
                return res.blob();
            })
            .then(function (blob) {
                return new Promise(function (resolve, reject) {
                    var reader = new FileReader();
                    reader.onload = function () { resolve(reader.result); };
                    reader.onerror = function () { reject(reader.error); };
                    reader.readAsDataURL(blob);
                });
            })
            .then(function (dataURL) {
                // Build the Polaroid exactly the same way as for an uploaded photo
                PolaroidCore.createPolaroidPhoto(dataURL);
            })
            .catch(function (err) {
                console.error("Could not load the photo from the camera:", err);
                if (window.AndroidBridge && window.AndroidBridge.toast) {
                    window.AndroidBridge.toast('Could not import the photo from the camera');
                }
            });
    };
});