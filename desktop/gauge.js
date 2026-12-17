(() => {
  "use strict";

  const canvas = document.getElementById("speed-gauge");
  const context = canvas.getContext("2d");
  const start = Math.PI * 5 / 6;
  const sweep = Math.PI * 4 / 3;
  const divisions = 25;
  const defaultRange = 250;

  let displayedSpeed = 0;

  function getRange(speed) {
    return defaultRange * (speed > defaultRange ? 2 ** Math.ceil(Math.log2(speed / defaultRange)) : 1);
  }

  function draw() {
    const { width, height } = canvas.getBoundingClientRect();
    if (!context || width < 60 || height < 30) return;

    const resolution = window.devicePixelRatio || 1;
    const pixelsWide = Math.round(width * resolution);
    const pixelsHigh = Math.round(height * resolution);
    if (canvas.width !== pixelsWide || canvas.height !== pixelsHigh) {
      canvas.width = pixelsWide;
      canvas.height = pixelsHigh;
    }
    context.setTransform(resolution, 0, 0, resolution, 0, 0);
    context.clearRect(0, 0, width, height);

    const x = width * 0.5;
    const y = height * 0.67;
    const horizontalRadius = Math.min((width - 66) * 0.5, height * 0.78);
    const verticalRadius = height * 0.51;
    const range = getRange(displayedSpeed);

    function arc(inset, limit, color, thickness) {
      context.beginPath();
      context.ellipse(x, y, horizontalRadius - inset, verticalRadius - inset, 0, start, limit);
      context.lineWidth = thickness;
      context.lineCap = "round";
      context.strokeStyle = color;
      context.stroke();
    }

    arc(0, start + sweep, "#343640", 8);
    arc(15, start + sweep, "#33353e", 1);

    context.font = '500 12px "Barlow", system-ui, sans-serif';
    context.textAlign = "center";
    context.textBaseline = "middle";
    context.fillStyle = "#b6b8c0";
    context.lineCap = "butt";

    for (let index = 0; index <= divisions; index += 1) {
      const angle = start + sweep * index / divisions;
      const cosine = Math.cos(angle);
      const sine = Math.sin(angle);
      const major = index % 5 === 0;
      const outer = major ? 14 : 10;
      context.beginPath();
      context.moveTo(x + (horizontalRadius + 6) * cosine, y + (verticalRadius + 6) * sine);
      context.lineTo(x + (horizontalRadius + outer) * cosine, y + (verticalRadius + outer) * sine);
      context.strokeStyle = major ? "#a9acb6" : "#555965";
      context.lineWidth = major ? 1.5 : 1;
      context.stroke();

      if (major) {
        context.fillText(
          String(range * index / divisions),
          x + (horizontalRadius + 27) * cosine,
          y + (verticalRadius + 25) * sine
        );
      }
    }

    const markerAngle = start + sweep * displayedSpeed / range;
    if (displayedSpeed > 0) {
      const gradient = context.createLinearGradient(x - horizontalRadius, y, x + horizontalRadius, y);
      gradient.addColorStop(0, "#ec3e2c");
      gradient.addColorStop(1, "#ff8270");
      arc(0, markerAngle, gradient, 8);
    }

    context.beginPath();
    context.arc(x + horizontalRadius * Math.cos(markerAngle), y + verticalRadius * Math.sin(markerAngle), 4, 0, Math.PI * 2);
    context.fillStyle = "#ff6d58";
    context.fill();
  }

  window.PitlaneGauge = {
    setSpeed(mbps) {
      displayedSpeed = Number.isFinite(mbps) ? Math.max(0, mbps) : 0;
      draw();
    },
  };

  new ResizeObserver(draw).observe(canvas);
  document.fonts.ready.then(draw);
  draw();
})();
